package host.vorv.llm.provider

import host.vorv.llm.CloudLlm
import host.vorv.llm.Llm
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Order 10: Kilo's anonymous gateway is a real keyless door in the pool.
 * It must be named like any other door, appended after keyed routes at runtime,
 * send no Authorization header, and never call an anonymous 401 a bad owner key.
 */
class KiloKeylessDoorTest {

    private lateinit var nvidia: MockWebServer
    private lateinit var kilo: MockWebServer

    private val nvidiaDegraded =
        """{"status":400,"title":"Bad Request","detail":"Function id '948fe171': DEGRADED function cannot be invoked"}"""

    @Before
    fun setUp() {
        nvidia = MockWebServer().apply { start() }
        kilo = MockWebServer().apply { start() }
    }

    @After
    fun tearDown() {
        runCatching { nvidia.shutdown() }
        runCatching { kilo.shutdown() }
    }

    private fun reply(text: String) = MockResponse().setResponseCode(200).setBody(
        """{"choices":[{"message":{"content":"$text"},"finish_reason":"stop"}]}""",
    )

    @Test
    fun `the keyless door is a real https free door with a plain caveat`() {
        val k = ProviderRegistry.keyless
        assertEquals("kilo", k.id)
        assertEquals("https://ai-gateway.kilo.ai/api/v1", k.baseUrl)
        assertEquals("upstage/solar-mini-4-5-free", k.defaultModel)
        assertFalse("Kilo must need no key", k.needsKey)
        assertEquals(Provider.AuthStyle.NONE, k.authStyle)
        assertTrue("Kilo must be marked free", k.freeTier)
        assertTrue("rate limit caveat is stated: ${k.notes}", k.notes.contains("200 requests"))
        assertTrue("data logging caveat is stated: ${k.notes}", k.notes.contains("logged"))
        assertTrue("free access can stop caveat is stated: ${k.notes}", k.notes.contains("stop"))
        assertEquals(k, ProviderRegistry.byId("kilo"))
    }

    @Test
    fun `runtime routes keep keyed doors first and append the keyless door last`() {
        val routes = ProviderPool.routesFor(
            providerId = "nvidia",
            cloudBaseUrl = "",
            cloudCustomModel = "",
            keys = mapOf("nvidia" to "nv-key"),
            includeKeyless = true,
        )
        assertEquals("nvidia", routes.first().providerId)
        // Every keyless door comes after every keyed door, best-ranked alias first.
        assertEquals(
            listOf("kilo", "pollinations"),
            routes.takeLast(2).map { it.providerId },
        )
        val kiloRoute = routes.first { it.providerId == "kilo" }
        assertTrue("keyless route must be allowed through", kiloRoute.keyOptional)
        assertFalse("keyless route must not need a fake key", kiloRoute.keyless)
        assertEquals("", kiloRoute.apiKey)
        assertTrue(kiloRoute.label.contains("Kilo AI Gateway"))
        assertTrue(kiloRoute.label.contains("upstage/solar-mini-4-5-free"))
        val pollinations = routes.last()
        assertEquals("pollinations", pollinations.providerId)
        assertTrue("Pollinations must be allowed through with no key", pollinations.keyOptional)
        assertEquals("", pollinations.apiKey)
        assertTrue(pollinations.label.contains("Pollinations (no key)"))
        assertEquals("openai-fast", pollinations.modelId)

        // With no key at all the runtime still has the real keyless doors; the
        // historical default call keeps its no-keyed-door behavior.
        val onlyKeyless = ProviderPool.routesFor("openrouter", "", "", emptyMap(), includeKeyless = true)
        assertEquals(listOf("kilo", "pollinations"), onlyKeyless.map { it.providerId })
        assertTrue(ProviderPool.routesFor("openrouter", "", "", emptyMap()).isEmpty())
    }

    @Test
    fun `a degraded NVIDIA 400 moves to Kilo with no Authorization header and names the reason`() = runBlocking {
        nvidia.enqueue(MockResponse().setResponseCode(400).setBody(nvidiaDegraded))
        kilo.enqueue(reply("kilo answered without a key"))
        val nvidiaRoute = ProviderChainLlm.Route(
            providerId = "nvidia",
            label = "NVIDIA build · nvidia/nemotron-3-ultra-550b-a55b",
            baseUrl = nvidia.url("/v1").toString().trimEnd('/'),
            apiKey = "nv-key",
            modelId = "nvidia/nemotron-3-ultra-550b-a55b",
        )
        val kiloRoute = ProviderChainLlm.Route(
            providerId = "kilo",
            label = "Kilo AI Gateway (no key) · upstage/solar-mini-4-5-free",
            baseUrl = kilo.url("/v1").toString().trimEnd('/'),
            apiKey = "",
            modelId = "upstage/solar-mini-4-5-free",
            keyOptional = true,
        )
        val chain = ProviderChainLlm(
            routes = listOf(nvidiaRoute, kiloRoute),
            engineFor = { r ->
                CloudLlm(
                    apiKey = r.apiKey,
                    baseUrl = r.baseUrl,
                    modelName = r.modelId,
                    provider = ProviderRegistry.byId(r.providerId) ?: ProviderRegistry.keyless,
                    client = OkHttpClient(),
                    maxAttempts = 1,
                    backoffMs = 0L,
                )
            },
        )

        val response = chain.step(listOf(Llm.Message("user", "hello")), emptyList())

        assertEquals("kilo answered without a key", (response as Llm.LlmResponse.Text).content)
        assertEquals(kiloRoute.label, chain.answeredBy)
        val reason = chain.lastFailure ?: ""
        assertTrue("refusal reason names NVIDIA and HTTP 400: $reason", reason.contains("NVIDIA build") && reason.contains("400"))
        val first = nvidia.takeRequest()
        assertEquals("Bearer nv-key", first.getHeader("Authorization"))
        val second = kilo.takeRequest()
        assertTrue("keyless door must not send Authorization: ${second.getHeader("Authorization")}", second.getHeader("Authorization") == null)
        assertNull(second.getHeader("x-api-key"))
    }

    @Test
    fun `a degraded NVIDIA model reaches Kilo before another NVIDIA model`() = runBlocking {
        nvidia.enqueue(MockResponse().setResponseCode(400).setBody(nvidiaDegraded))
        nvidia.enqueue(reply("same door alternate answered"))
        kilo.enqueue(reply("keyless door answered"))
        val nvidiaRoute = ProviderChainLlm.Route(
            providerId = "nvidia",
            label = "NVIDIA build · nvidia/nemotron-3-ultra-550b-a55b",
            baseUrl = nvidia.url("/v1").toString().trimEnd('/'),
            apiKey = "nv-key",
            modelId = "nvidia/nemotron-3-ultra-550b-a55b",
            alternateModels = listOf("nvidia/nemotron-3.5-lightning-30b-a3b"),
        )
        val kiloRoute = ProviderChainLlm.Route(
            providerId = "kilo",
            label = "Kilo AI Gateway (no key) · upstage/solar-mini-4-5-free",
            baseUrl = kilo.url("/v1").toString().trimEnd('/'),
            apiKey = "",
            modelId = "upstage/solar-mini-4-5-free",
            keyOptional = true,
        )
        val chain = ProviderChainLlm(
            routes = listOf(nvidiaRoute, kiloRoute),
            engineFor = { r ->
                CloudLlm(
                    apiKey = r.apiKey,
                    baseUrl = r.baseUrl,
                    modelName = r.modelId,
                    provider = ProviderRegistry.byId(r.providerId) ?: ProviderRegistry.keyless,
                    client = OkHttpClient(),
                    maxAttempts = 1,
                    backoffMs = 0L,
                )
            },
        )

        val response = chain.step(listOf(Llm.Message("user", "hello")), emptyList())

        assertEquals("keyless door answered", (response as Llm.LlmResponse.Text).content)
        assertEquals(kiloRoute.label, chain.answeredBy)
        assertEquals("the same-door alternate must not be called before the cross-provider door", 1, nvidia.requestCount)
        assertTrue("the refused NVIDIA model is named: ${chain.lastFailure}", (chain.lastFailure ?: "").contains("nemotron-3-ultra-550b-a55b"))
        assertTrue("the refusal is named: ${chain.lastFailure}", (chain.lastFailure ?: "").contains("400"))
    }

    @Test
    fun `when Kilo fails the same-door NVIDIA alternate is still tried`() = runBlocking {
        nvidia.enqueue(MockResponse().setResponseCode(400).setBody(nvidiaDegraded))
        nvidia.enqueue(reply("same door alternate answered"))
        kilo.enqueue(MockResponse().setResponseCode(503).setBody("""{"error":"busy"}"""))
        val nvidiaRoute = ProviderChainLlm.Route(
            providerId = "nvidia",
            label = "NVIDIA build · nvidia/nemotron-3-ultra-550b-a55b",
            baseUrl = nvidia.url("/v1").toString().trimEnd('/'),
            apiKey = "nv-key",
            modelId = "nvidia/nemotron-3-ultra-550b-a55b",
            alternateModels = listOf("nvidia/nemotron-3.5-lightning-30b-a3b"),
        )
        val kiloRoute = ProviderChainLlm.Route(
            providerId = "kilo",
            label = "Kilo AI Gateway (no key) · upstage/solar-mini-4-5-free",
            baseUrl = kilo.url("/v1").toString().trimEnd('/'),
            apiKey = "",
            modelId = "upstage/solar-mini-4-5-free",
            keyOptional = true,
        )
        val chain = ProviderChainLlm(
            routes = listOf(nvidiaRoute, kiloRoute),
            engineFor = { r ->
                CloudLlm(
                    apiKey = r.apiKey,
                    baseUrl = r.baseUrl,
                    modelName = r.modelId,
                    provider = ProviderRegistry.byId(r.providerId) ?: ProviderRegistry.keyless,
                    client = OkHttpClient(),
                    maxAttempts = 1,
                    backoffMs = 0L,
                )
            },
        )

        val response = chain.step(listOf(Llm.Message("user", "hello")), emptyList())

        assertEquals("same door alternate answered", (response as Llm.LlmResponse.Text).content)
        assertEquals("NVIDIA build · nvidia/nemotron-3.5-lightning-30b-a3b", chain.answeredBy)
        assertEquals(2, nvidia.requestCount)
        assertEquals(1, kilo.requestCount)
    }

    @Test
    fun `anonymous 401 on the keyless door rests it without claiming the owner key is bad`() = runBlocking {
        kilo.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"anonymous free access disabled"}"""))
        val router = ProviderRouter()
        val route = ProviderChainLlm.Route(
            providerId = "kilo",
            label = "Kilo AI Gateway (no key) · upstage/solar-mini-4-5-free",
            baseUrl = kilo.url("/v1").toString().trimEnd('/'),
            apiKey = "",
            modelId = "upstage/solar-mini-4-5-free",
            keyOptional = true,
        )
        val chain = ProviderChainLlm(
            routes = listOf(route),
            router = router,
            engineFor = { r ->
                CloudLlm(
                    apiKey = r.apiKey,
                    baseUrl = r.baseUrl,
                    modelName = r.modelId,
                    provider = ProviderRegistry.keyless,
                    client = OkHttpClient(),
                    maxAttempts = 1,
                    backoffMs = 0L,
                )
            },
        )
        try {
            chain.step(listOf(Llm.Message("user", "hello")), emptyList())
            throw AssertionError("an anonymous 401 must fail the step")
        } catch (e: ProviderChainExhaustedException) {
            val text = e.message ?: ""
            assertTrue("must explain anonymous access: $text", text.contains("refused anonymous free access (HTTP 401)"))
            assertFalse("must not blame the owner's key: $text", text.contains("Needs a new key"))
        }
        assertFalse("keyless door must not be marked as a refused owner key", router.keyRefused("kilo"))
        val rest = router.restingUntil("kilo")
        assertNotNull("keyless anonymous refusal must rest the door", rest)
        assertTrue("rest covers the daily window", rest!! > System.currentTimeMillis() + 60_000)
    }

}
