package host.vorv.llm.provider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

/**
 * The pool is what stops a closed free door ending the work.
 *
 * These pin the three things the owner asked for and can check on his phone:
 * the order (best quality first, all free, no card), the skipping of a door
 * with no key, and the plain line in Setup.
 */
class ProviderPoolStatusTest {

    private val utc = TimeZone.getTimeZone("UTC")
    /** 2026-12-11 10:00 UTC, parsed rather than counted by hand. */
    private val now: Long = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US)
        .apply { timeZone = utc }
        .parse("2026-12-11T10:00:00Z")!!.time

    @Test
    fun `the try order is the owner's order`() {
        assertEquals(
            listOf(
                "nvidia", "groq", "gemini", "openrouter", "cohere", "lightning",
                "huggingface",
            ),
            ProviderPool.order,
        )
        // One list decides the order; the presets follow it.
        assertEquals(ProviderPool.order, ProviderPool.providers().map { it.id })
    }

    @Test
    fun `every door is https, free to sign up for, and offers a real model`() {
        ProviderPool.providers().forEach { p ->
            assertTrue("${p.id} must use https", p.baseUrl.startsWith("https://"))
            assertFalse("${p.id} must not claim to be paid", p.baseUrl.isBlank())
            val model = p.defaultModel.ifBlank { p.suggestions.firstOrNull().orEmpty() }
            assertTrue("${p.id} needs a model", model.isNotBlank())
            assertFalse(
                "${p.id} must not offer a removed model ($model)",
                ProviderRegistry.isRemovedModelId(model),
            )
            assertTrue(
                "${p.id} must rest at least a minute after a rate limit",
                p.rateRestMinutes >= 1,
            )
            assertTrue(
                "${p.id} must rest hours after a daily quota, not a minute",
                p.dailyRestMinutes >= 60,
            )
        }
        // No door needs a card: that is a fact about the vendors, and the
        // shipped entries do not include the one route that is not free.
        assertEquals(false, ProviderRegistry.byId("huggingface")!!.freeTier)
    }

    @Test
    fun `a door with no key, a blank address or an unfilled placeholder is skipped`() {
        val nvidia = ProviderRegistry.byId("nvidia")!!
        val groq = ProviderRegistry.byId("groq")!!
        val placeholder = Provider.custom(
            "https://api.example.com/accounts/{account_id}/ai/v1",
            "placeholder",
        ).copy(id = "placeholder")
        val custom = Provider.custom("https://mine.test/v1", "mine")

        val routes = ProviderChainLlm.routes(
            chosen = groq,
            chosenBaseUrl = "",
            chosenModelId = "",
            keyFor = { p ->
                when (p.id) {
                    "nvidia" -> "nv-key"
                    "groq" -> "groq-key"
                    "placeholder" -> "ph-key"
                    // The address still holds a placeholder, so the key alone
                    // is not enough — this door is skipped, not tried and failed.
                    else -> ""
                }
            },
            others = listOf(nvidia, placeholder, groq, custom),
        )

        assertEquals(listOf("nvidia", "groq"), routes.map { it.providerId })
        // Each door carries its own model and address; no vendor is sent
        // another vendor's model id.
        assertEquals("nvidia/nemotron-3-ultra-550b-a55b", routes[0].modelId)
        assertEquals("qwen/qwen3.8-27b", routes[1].modelId)
    }

    @Test
    fun `routesFor upgrades the old small NVIDIA default and skips keyless doors`() {
        val routes = ProviderPool.routesFor(
            providerId = "nvidia",
            cloudBaseUrl = "https://integrate.api.nvidia.com/v1",
            cloudCustomModel = "nvidia/nemotron-3.5-bolt-e4b",
            keys = mapOf("nvidia" to "nv-key"),
        )
        assertEquals(listOf("nvidia"), routes.map { it.providerId })
        assertEquals("nvidia/nemotron-3-ultra-550b-a55b", routes.single().modelId)
        assertTrue(
            "no keyed door means no cloud route",
            ProviderPool.routesFor("openrouter", "", "", emptyMap()).isEmpty(),
        )
    }

    @Test
    fun `a Cohere key gets its best ranked model and Pollinations needs no key`() {
        val routes = ProviderPool.routesFor(
            providerId = "cohere",
            cloudBaseUrl = "",
            cloudCustomModel = "",
            keys = mapOf("cohere" to "co-key"),
            includeKeyless = true,
        )
        assertEquals(
            listOf("cohere", "kilo", "pollinations"),
            routes.map { it.providerId },
        )
        val cohere = routes.first()
        assertEquals("https://api.cohere.ai/compatibility/v1", cohere.baseUrl)
        assertEquals("command-a-plus-05-2026", cohere.modelId)
        assertTrue("North Mini Code must be a same-door alternate", cohere.alternateModels.contains("north-mini-code-1.0"))
        val pollinations = routes.last()
        assertEquals("", pollinations.apiKey)
        assertTrue(pollinations.keyOptional)
        // Its auth style is NONE, so even a stray saved key never becomes a header.
        val builder = okhttp3.Request.Builder()
            .url(ProviderRegistry.chatCompletionsUrl(pollinations.baseUrl))
        val sent = BrainHttp.applyAuth(builder, ProviderRegistry.byId("pollinations"), "stray-key").build()
        assertNull(sent.header("Authorization"))
    }

    @Test
    fun `a key left behind for a removed door is never used`() {
        // SambaNova and Cloudflare were removed because their keys were too
        // hard to get. A phone that still has a saved key or selected id for
        // either must not keep calling them or land on a dead door.
        val routes = ProviderPool.routesFor(
            providerId = "cloudflare",
            cloudBaseUrl = "",
            cloudCustomModel = "",
            keys = mapOf(
                "cloudflare" to "old-cf-key",
                "sambanova" to "old-sn-key",
                "nvidia" to "nv-key",
            ),
        )
        assertEquals(listOf("nvidia"), routes.map { it.providerId })
        assertEquals("nvidia/nemotron-3-ultra-550b-a55b", routes.single().modelId)
    }

    @Test
    fun `only a keyed NVIDIA door is offered with its big model when the chosen door has no key`() {
        val routes = ProviderChainLlm.routes(
            chosen = ProviderRegistry.byId("openrouter")!!,
            chosenBaseUrl = "https://openrouter.ai/api/v1",
            chosenModelId = "openrouter/free",
            keyFor = { p -> if (p.id == "nvidia") "nv-key" else "" },
        )
        assertEquals(listOf("nvidia"), routes.map { it.providerId })
        assertEquals("nvidia/nemotron-3-ultra-550b-a55b", routes[0].modelId)
    }

    @Test
    fun `the owner's own address goes first, and the rest keep the pool order`() {
        val custom = Provider.custom("https://mine.test/v1", "mine")
        val routes = ProviderChainLlm.routes(
            chosen = custom,
            chosenBaseUrl = "https://mine.test/v1",
            chosenModelId = "my-coder",
            keyFor = { p ->
                when (p.id) {
                    "nvidia" -> "nv"
                    "groq" -> "gq"
                    "custom" -> "mine"
                    else -> ""
                }
            },
            others = listOf(ProviderRegistry.byId("nvidia")!!, ProviderRegistry.byId("groq")!!, custom),
        )
        assertEquals(listOf("custom", "nvidia", "groq"), routes.map { it.providerId })
        assertEquals("my-coder", routes[0].modelId)
    }

    @Test
    fun `the status line names the door in use, the resting ones, and the moves`() {
        val line = ProviderPool.statusText(
            current = "Groq · qwen/qwen3.8-27b",
            doors = listOf(
                ProviderPool.Door("Groq", hasKey = true),
                ProviderPool.Door(
                    "Google Gemini",
                    hasKey = true,
                    restingUntil = now + 23 * 60 * 60_000L, // 09:00 the next day
                ),
                ProviderPool.Door("Lightning AI", hasKey = true, keyRefused = true),
            ),
            switchesToday = 2,
            now = now,
            zone = utc,
        )

        assertEquals(
            "Using Groq · qwen/qwen3.8-27b now. Resting: Google Gemini until 09:00 tomorrow. " +
                "Needs a new key: Lightning AI. Vorv moved to another door 2 times today.",
            line,
        )
    }

    @Test
    fun `a refused key is not also shown as resting until a near date`() {
        // 0.9.54 real screen: after NVIDIA refused a bad key the status read
        // "Resting: NVIDIA build until 21 Nov 21:50. Needs a new key: NVIDIA
        // build." The 100-year sentinel was formatted without its year, so it
        // looked like a rest that ends soon; a refused key is not resting.
        val line = ProviderPool.statusText(
            current = null,
            doors = listOf(
                ProviderPool.Door(
                    "NVIDIA build",
                    hasKey = true,
                    keyRefused = true,
                    restingUntil = now + 100L * 365 * 24 * 60 * 60_000L,
                ),
            ),
            switchesToday = 0,
            now = now,
            zone = utc,
        )
        assertTrue(line, line.contains("Needs a new key: NVIDIA build."))
        assertFalse(line, line.contains("Resting:"))
    }

    @Test
    fun `a pool with no key at all says exactly that`() {
        val line = ProviderPool.statusText(
            current = null,
            doors = listOf(ProviderPool.Door("NVIDIA build", hasKey = false)),
            switchesToday = 0,
            now = now,
            zone = utc,
        )
        assertEquals(
            "No door has a key yet. Paste one below, and Vorv uses whichever door answers.",
            line,
        )
    }

    @Test
    fun `a rest ends at a stated time, today or tomorrow`() {
        assertEquals("14:32", ProviderPool.whenText(now + 4 * 60 * 60_000L + 32 * 60_000L, now, utc))
        assertEquals("09:00 tomorrow", ProviderPool.whenText(now + 23 * 60 * 60_000L, now, utc))
        assertEquals(
            "15 Dec 09:00",
            ProviderPool.whenText(now + 3 * 24 * 60 * 60_000L + 23 * 60 * 60_000L, now, utc),
        )
    }

    @Test
    fun `a door that refused its key stays out of the way until a new key is saved`() {
        var now2 = 1_700_000_000_000L
        val router = ProviderRouter(clock = { now2 })
        router.record("nvidia", code = 401)
        assertTrue(router.keyRefused("nvidia"))
        assertTrue("a refused key must not be tried again", router.isResting("nvidia"))
        // Time alone does not open it.
        now2 += 400L * 24 * 60 * 60_000L
        assertTrue(router.keyRefused("nvidia"))
        // A new key does.
        router.forgetKeyRefusal("nvidia")
        assertFalse(router.keyRefused("nvidia"))
        assertNull(router.restingUntil("nvidia"))
    }
}
