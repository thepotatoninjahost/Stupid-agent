package host.vorv.llm.provider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The router and the registry are the answer to "the one cloud model was overloaded and the app
 * had nothing else". These tests pin the behaviour that makes that answer real:
 * one address form, the owner's own provider honoured, and a broken key never
 * silently preferred over a working one.
 */
class ProviderRegistryTest {

    @Test
    fun `every preset has a unique id and an https address`() {
        val ids = ProviderRegistry.presets.map { it.id }
        assertEquals("preset ids must be unique", ids.size, ids.toSet().size)
        ProviderRegistry.presets.forEach { p ->
            // The owner's own entry starts blank on purpose: it is filled in
            // from Setup, and an invented address would be a lie.
            if (p.baseUrl.isBlank()) {
                assertEquals("only the owner's own entry may start empty", "custom", p.id)
                return@forEach
            }
            assertTrue("${p.id} must use https", p.baseUrl.startsWith("https://"))
            assertTrue("${p.id} must not end in a slash", !p.baseUrl.endsWith("/"))
        }
    }

    @Test
    fun `the ids named in the model screenshots are never offered`() {
        val blocked = listOf(
            "openai/gpt-oss-20b",
            "openai/gpt-oss-safeguard-20b",
            "openai/gpt-oss-120b",
            "meta-llama/llama-prompt-guard-2-22m",
            "meta-llama/llama-prompt-guard-2-86m",
            "allam-2-7b",
            "canopylabs/orpheus-arabic-saudi",
        )
        blocked.forEach { assertTrue("$it must be hidden", ProviderRegistry.isRemovedModelId(it)) }
        // Case and padding come from a provider's own list, so they must not
        // open a hole in the filter.
        assertTrue(ProviderRegistry.isRemovedModelId("  OpenAI/GPT-OSS-20B "))
        // Neighbours are not swept up with them.
        assertFalse(ProviderRegistry.isRemovedModelId("openai/gpt-oss-20b-vision"))
        assertFalse(ProviderRegistry.isRemovedModelId("google/gemma-4-31b-it:free"))
        assertEquals(8, ProviderRegistry.hiddenModelCount(blocked + listOf("glm-5")))
    }

    @Test
    fun `the shipped list is the free pool, in the owner's order, and nothing else grows back`() {
        assertEquals(
            listOf(
                "nvidia", "groq", "gemini", "openrouter", "cohere", "lightning",
                "huggingface", "custom",
            ),
            ProviderRegistry.presets.map { it.id },
        )
        // SambaNova and Cloudflare were too difficult to get a key from
        // (owner report, 2026-12-26), so neither is offered at all.
        assertNull(ProviderRegistry.byId("sambanova"))
        assertNull(ProviderRegistry.byId("cloudflare"))
        // A saved id for a removed door lands on the default, not on a dead id.
        assertEquals("nvidia", ProviderRegistry.orDefault("sambanova").id)
        assertEquals("nvidia", ProviderRegistry.orDefault("cloudflare").id)
        // A provider that was removed keeps its key in storage but never the
        // selection: the app lands on the default route instead of a dead id.
        assertEquals("nvidia", ProviderRegistry.orDefault("deepseek").id)
        assertEquals("nvidia", ProviderRegistry.orDefault("a-provider-that-was-removed").id)
        assertNull(ProviderRegistry.byId("google"))
        assertNull(ProviderRegistry.byId("openai"))
        assertNull(ProviderRegistry.byId("anthropic"))
        // A typed address still works for a provider that is no longer shipped.
        val adHoc = ProviderRegistry.byIdOrCustom("deepseek", "https://api.deepseek.com/v1")
        assertEquals("https://api.deepseek.com/v1", adHoc.baseUrl)
    }

    @Test
    fun `Lightning AI points at the new address its old one told us to use`() {
        // The old https://lightning.ai/api/v1 answers HTTP 410 "moved" and
        // names https://platform.lightning.ai/api/v1 for OpenAI-compatible
        // clients. That address answered GET /models with 200 on 2026-12-26.
        val lightning = ProviderRegistry.byId("lightning")!!
        assertEquals("https://platform.lightning.ai/api/v1", lightning.baseUrl)
        assertEquals(
            "https://platform.lightning.ai/api/v1/models",
            ProviderRegistry.modelsUrl(lightning.baseUrl, lightning.modelsPath),
        )
        assertEquals(
            "https://platform.lightning.ai/api/v1/chat/completions",
            ProviderRegistry.chatCompletionsUrl(lightning.baseUrl),
        )
    }

    @Test
    fun `Cohere points chat at its OpenAI-compatible address and the model list at its v1 API`() {
        // Checked 2026-12-26: their OpenAI-compatibility guide names
        // https://api.cohere.ai/compatibility/v1, and the list-models reference
        // is GET https://api.cohere.ai/v1/models (response shape {"models":[…]}).
        val cohere = ProviderRegistry.byId("cohere")!!
        assertTrue("Cohere is a free-trial door", cohere.freeTier)
        assertEquals("https://api.cohere.ai/compatibility/v1", cohere.baseUrl)
        assertEquals(
            "https://api.cohere.ai/compatibility/v1/chat/completions",
            ProviderRegistry.chatCompletionsUrl(cohere.baseUrl),
        )
        assertEquals(
            "https://api.cohere.ai/v1/models",
            ProviderRegistry.modelsUrl(cohere.baseUrl, cohere.modelsPath),
        )
        assertEquals("command-a-plus-05-2026", cohere.defaultModel)
        assertTrue(cohere.suggestions.contains("north-mini-code-1.0"))
        assertTrue("the trial limit is stated: ${cohere.notes}", cohere.notes.contains("1,000 requests a month"))
        // A full https modelsPath is used as it stands by modelsUrl.
        assertEquals(
            "https://api.cohere.ai/v1/models",
            ProviderRegistry.modelsUrl("https://api.cohere.ai/compatibility/v1", "https://api.cohere.ai/v1/models"),
        )
    }

    @Test
    fun `Pollinations is a real keyless https door that replaces the removed ones`() {
        // Checked 2026-12-26: POST https://text.pollinations.ai/openai and
        // .../openai/chat/completions answered 200 with no key (real tool_calls
        // too), and GET .../openai/models listed openai-fast.
        val p = ProviderRegistry.byId("pollinations")!!
        assertEquals(ProviderRegistry.POLLINATIONS_ID, p.id)
        assertEquals("https://text.pollinations.ai/openai", p.baseUrl)
        assertTrue("Pollinations must need no key", p.freeTier && !p.needsKey)
        assertEquals(Provider.AuthStyle.NONE, p.authStyle)
        assertTrue("Pollinations must be marked free", p.freeTier)
        assertEquals(
            "https://text.pollinations.ai/openai/chat/completions",
            ProviderRegistry.chatCompletionsUrl(p.baseUrl),
        )
        assertEquals(
            "https://text.pollinations.ai/openai/models",
            ProviderRegistry.modelsUrl(p.baseUrl, p.modelsPath),
        )
        assertEquals("openai-fast", p.defaultModel)
        assertTrue("the rotating alias is stated: ${p.notes}", p.notes.contains("rotates"))
        assertTrue("the stop caveat is stated: ${p.notes}", p.notes.contains("stop"))
        assertTrue(ProviderRegistry.keylessDoors.any { it.id == p.id })
        assertTrue(ProviderRegistry.allDoors().any { it.id == p.id })
        // The removed doors stay removed: they were replaced, not grown back.
        assertNull(ProviderRegistry.byId("sambanova"))
        assertNull(ProviderRegistry.byId("cloudflare"))
    }

    @Test
    fun `Hugging Face is offered, and says it is not a no-cost route`() {
        val hf = ProviderRegistry.byId("huggingface")!!
        assertEquals("https://router.huggingface.co/v1", hf.baseUrl)
        assertEquals("/models", hf.modelsPath)
        // Their pricing doc: free accounts get no monthly credits.
        assertFalse(hf.freeTier)
        assertTrue(hf.notes.contains("no monthly credits"))
        assertTrue(hf.suggestions.any { it.endsWith(":fastest") })
    }

    @Test
    fun `the default provider is NVIDIA with the big free model the owner asked for`() {
        assertEquals("nvidia", ProviderRegistry.DEFAULT_ID)
        val d = ProviderRegistry.byId(ProviderRegistry.DEFAULT_ID)!!
        assertEquals("https://integrate.api.nvidia.com/v1", d.baseUrl)
        assertEquals("nvidia/nemotron-3-ultra-550b-a55b", d.defaultModel)
        // An install that still holds a removed provider id (or nothing) must
        // land on the default route rather than on a provider that no longer
        // exists.
        assertEquals(ProviderRegistry.DEFAULT_ID, ProviderRegistry.orDefault("").id)
        assertEquals(ProviderRegistry.DEFAULT_ID, ProviderRegistry.orDefault("removed-provider").id)
        assertEquals("key.nvidia", host.vorv.data.SecretsStore.prefNameFor("nvidia"))
    }

    @Test
    fun `NVIDIA starts on the big free 550B model, not a small model`() {
        val nvidia = ProviderRegistry.byId("nvidia")!!
        assertEquals("nvidia/nemotron-3-ultra-550b-a55b", nvidia.defaultModel)
        assertEquals("nvidia/nemotron-3-ultra-550b-a55b", nvidia.suggestions.first())
    }

    @Test
    fun `chat url is built once, without doubling the path`() {
        assertEquals(
            "https://openrouter.ai/api/v1/chat/completions",
            ProviderRegistry.chatCompletionsUrl("https://openrouter.ai/api/v1"),
        )
        assertEquals(
            "https://openrouter.ai/api/v1/chat/completions",
            ProviderRegistry.chatCompletionsUrl("https://openrouter.ai/api/v1/"),
        )
        // An owner who pasted the full endpoint (a very common paste) must not
        // end up calling /chat/completions/chat/completions.
        assertEquals(
            "https://example.test/v1/chat/completions",
            ProviderRegistry.chatCompletionsUrl("https://example.test/v1/chat/completions"),
        )
    }

    // A-184: every GET /models goes through modelsUrl, which had no test.
    @Test
    fun `models url is built once, with or without a trailing slash`() {
        assertEquals(
            "https://openrouter.ai/api/v1/models",
            ProviderRegistry.modelsUrl("https://openrouter.ai/api/v1"),
        )
        assertEquals(
            "https://openrouter.ai/api/v1/models",
            ProviderRegistry.modelsUrl("https://openrouter.ai/api/v1/"),
        )
        // A path without its leading slash is normalised, not doubled.
        assertEquals(
            "https://example.test/v1/models",
            ProviderRegistry.modelsUrl("https://example.test/v1", "models"),
        )
    }

    @Test
    fun `the custom chip carries the owner's saved address for model refresh`() {
        // 0.9.54 real-screen: Refresh model list on Custom failed with
        // "Expected URL scheme 'http' or 'https' but no scheme" because the
        // preset custom chip has a blank baseUrl.
        val p = ProviderRegistry.byIdOrCustom("custom", "https://fake.vorv.test:8443/v1")
        assertEquals("custom", p.id)
        assertEquals("https://fake.vorv.test:8443/v1", p.baseUrl)
        assertEquals("Custom / self-hosted", p.label)
        assertEquals(
            "https://fake.vorv.test:8443/v1/models",
            ProviderRegistry.modelsUrl(p.baseUrl, p.modelsPath),
        )
    }

    @Test
    fun `an unknown id becomes the owner's own provider, not a crash`() {
        val p = ProviderRegistry.byIdOrCustom("mine", "https://llm.example.test/v1")
        assertEquals("https://llm.example.test/v1", p.baseUrl)
        assertEquals("mine", p.label)
        // One custom slot, one key slot: two different pasted addresses must
        // not quietly share (or each need) a separate key.
        assertEquals("key.custom", p.keyId)
    }

    @Test
    fun `the owner's provider with no key is never ordered first`() {
        val router = ProviderRouter()
        val custom = Provider.custom("https://llm.example.test/v1")
        val real = ProviderRegistry.byId(ProviderRegistry.DEFAULT_ID)!!
        val order = router.order(
            chosen = custom.id,
            candidates = listOf(custom, real),
            hasKey = { it.id == real.id },
        )
        assertEquals(listOf(real.id), order.map { it.id })
    }

    @Test
    fun `a broken key is tried after a working one`() {
        val router = ProviderRouter()
        val a = Provider("a", "A", "https://a.test/v1")
        val b = Provider("b", "B", "https://b.test/v1")
        router.record("a", code = 401)
        val order = router.order("a", listOf(a, b), hasKey = { true })
        assertEquals("the chosen provider still goes first while it is usable", "a", order.first().id)
        // But a provider that is not the chosen one and has a broken key is
        // last, so one dead key cannot cost a task its first attempt.
        val second = router.order("b", listOf(a, b), hasKey = { true })
        assertEquals(listOf("b", "a"), second.map { it.id })
    }

    @Test
    fun `out of credit cools down far longer than a busy provider`() {
        var now = 1_000_000L
        val router = ProviderRouter(clock = { now })
        val busy = router.record("busy", code = 429)
        val broke = router.record("broke", code = 402)
        assertTrue("a rate limit must not disable a provider for long",
            busy.until - now in 1..120_000)
        assertTrue("no credit must not be retried every minute",
            broke.until - now >= 10 * 60_000)
        assertEquals(ProviderRouter.Health.BUSY, router.state("busy").health)
        assertEquals(ProviderRouter.Health.NO_CREDIT, router.state("broke").health)
    }

    @Test
    fun `a good answer clears the previous failure`() {
        val router = ProviderRouter()
        router.record("a", code = 429)
        assertEquals(ProviderRouter.Health.BUSY, router.state("a").health)
        router.record("a", code = 200)
        assertEquals(ProviderRouter.Health.OK, router.state("a").health)
        assertEquals(0L, router.state("a").until)
    }
    /**
     * #104: the family filter was a raw substring test on the whole id, so any
     * future model whose id merely contained those three letters was hidden
     * without a line in removedIds. A family must be a whole id segment.
     */
    @Test
    fun `the removed family needs a whole id segment`() {
        assertTrue(ProviderRegistry.isRemovedModelId("glm-4.7"))
        assertTrue(ProviderRegistry.isRemovedModelId("glm"))
        assertTrue(ProviderRegistry.isRemovedModelId("vendor:glm:latest"))
        assertFalse(
            "a substring is not a family membership",
            ProviderRegistry.isRemovedModelId("acme/glmthing-1"),
        )
        assertFalse(ProviderRegistry.isRemovedModelId("glmnet-regressor"))
    }

    @Test
    fun `no preset offers a GLM model, and a live listing cannot offer one either`() {
        val offered = ProviderRegistry.presets.flatMap { it.suggestions + it.defaultModel }
        assertTrue("no compiled GLM id may survive: $offered", offered.none { ProviderRegistry.isRemovedModelId(it) })
        assertTrue(ProviderRegistry.isRemovedModelId("glm-4.7-flash"))
        assertTrue(ProviderRegistry.isRemovedModelId("glm-4.7"))
        assertTrue(ProviderRegistry.isRemovedModelId("GLM-5.3-Flash"))
        assertTrue(!ProviderRegistry.isRemovedModelId("qwen/qwen3-coder"))
        assertEquals(null, ProviderRegistry.byId("removed-provider"))
    }
}
