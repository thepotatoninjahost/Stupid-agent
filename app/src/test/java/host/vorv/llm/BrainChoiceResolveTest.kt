package host.vorv.llm

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 0.9.18 — the four screenshots of 2026-11-17, turned into rules.
 *
 * Each test is a state the owner actually saw, and the answer the app must
 * give now instead of "I have no brain to think with yet". With the on-phone
 * model removed on 2026-12-25 there is exactly one kind of brain left: the
 * cloud provider. These pin the cloud half.
 */
class BrainChoiceResolveTest {

    private fun facts(
        key: Boolean = false,
        model: String = "",
        probe: BrainFacts.Exchange? = null,
        exchange: BrainFacts.Exchange? = null,
        keyError: String? = null,
        baseUrl: String = "https://openrouter.ai/api/v1",
    ) = BrainFacts(
        providerId = "openrouter",
        providerLabel = "OpenRouter",
        baseUrl = baseUrl,
        modelId = model,
        keyPresent = key,
        keyReadError = keyError,
        lastProbe = probe,
        lastExchange = exchange,
    )

    private fun ok200(text: String, at: Long = 1_000L) = BrainFacts.Exchange(
        url = "https://openrouter.ai/api/v1/chat/completions",
        model = "m",
        authorizationSent = true,
        code = 200,
        body = """{"choices":[{"message":{"content":"$text"}}]}""",
        at = at,
    )

    // A-56: a custom address with no model is refused by BrainTarget.refusal,
    // so the header must not call it usable and let the send fail later.
    @Test
    fun `a custom address with no model is not a usable brain`() {
        val r = BrainChoice.resolve(
            facts(key = true, model = "", baseUrl = "https://example.com/v1"),
        )
        assertFalse(r.usable)
        assertTrue(r.reason!!.contains("model"))
    }

    @Test
    fun `a 403 from a fallback door does not block the selected working provider`() {
        // 0.9.54 real screen: custom server down -> chain tried NVIDIA's stored
        // bad key -> lastExchange held NVIDIA's 403 -> header read "No brain yet"
        // and every later send was refused even after the custom server returned
        // and the provider's own probe was 200 VORV_KEY_OK.
        val goodCustomProbe = BrainFacts.Exchange(
            url = "https://fake.vorv.test:8443/v1/chat/completions",
            model = "fake-vorv-1",
            authorizationSent = true,
            code = 200,
            body = """{"choices":[{"message":{"content":"VORV_KEY_OK"}}]}""",
            at = 1_000L,
        )
        val nvidia403 = BrainFacts.Exchange(
            url = "https://integrate.api.nvidia.com/v1/chat/completions",
            model = "nvidia/nemotron-3-ultra-550b-a55b",
            authorizationSent = true,
            code = 403,
            body = """{"status":403,"title":"Forbidden","detail":"Authorization failed"}""",
            at = 2_000L,
        )
        val r = BrainChoice.resolve(
            facts(
                key = true,
                model = "fake-vorv-1",
                baseUrl = "https://fake.vorv.test:8443/v1",
                probe = goodCustomProbe,
                exchange = nvidia403,
            ),
        )
        assertTrue("a different door's failure must not block this key: ${r.reason}", r.usable)
    }

    @Test
    fun `a refused-key reason never echoes the provider's raw JSON body`() {
        val refused = BrainFacts.Exchange(
            url = "https://api.example.com/v1/chat/completions",
            model = "m",
            authorizationSent = true,
            code = 403,
            body = """{"status":403,"title":"Forbidden","detail":"Authorization failed"}""",
        )
        val r = BrainChoice.resolve(
            facts(key = true, model = "m", baseUrl = "https://api.example.com/v1", exchange = refused),
        )
        assertFalse(r.usable)
        assertTrue(r.reason!!, r.reason!!.contains("refused the key"))
        assertFalse(r.reason!!, r.reason!!.contains("Authorization failed"))
        assertFalse(r.reason!!, r.reason!!.contains("{"))
    }

    @Test
    fun `an empty 200 is not a working brain`() {
        val r = BrainChoice.resolve(
            facts(key = true, model = "qwen/qwen3-coder", probe = ok200("")),
        )
        assertFalse(r.usable)
        assertTrue(r.reason!!.contains("no text"))
        assertTrue(r.reason!!.contains("retired"))
    }

    @Test
    fun `a reply cut off at its output ceiling is not a retired model`() {
        // Screenshot 2026-11-23: HTTP 200, finish_reason=length, empty content
        // from a model that answers perfectly well. The gate called it retired
        // and pushed the owner off the cloud for good.
        val truncated = BrainFacts.Exchange(
            url = "https://openrouter.ai/api/v1/chat/completions",
            model = "qwen/qwen3-coder-next",
            authorizationSent = true,
            code = 200,
            body = """{"id":"gen-1","model":"qwen/qwen3-coder-next","choices":[""" +
                """{"message":{"content":"","reasoning":""},"finish_reason":"length"}]}""",
            at = 2_000L,
        )
        val r = BrainChoice.resolve(
            facts(key = true, model = "qwen/qwen3-coder-next", probe = truncated),
        )
        assertTrue("a cut-off reply must not close the gate: ${r.reason}", r.usable)
    }

    @Test
    fun `a custom model with no key is labelled and refused`() {
        val r = BrainChoice.resolve(facts(key = false, model = "NVIDIA: Nemotron 3 Ultra"))
        assertFalse(r.usable)
        assertTrue(r.label, r.label.contains("no key"))
        assertTrue(r.reason!!.contains("no key saved for OpenRouter"))
    }

    @Test
    fun `a key that the provider refuses stops the claim, not just the message`() {
        val r = BrainChoice.resolve(
            facts(
                key = true,
                model = "m",
                exchange = BrainFacts.Exchange(
                    url = "https://openrouter.ai/api/v1/chat/completions",
                    model = "m",
                    authorizationSent = true,
                    code = 401,
                    body = """{"error":{"message":"Missing Authentication header"}}""",
                    at = 2_000L,
                ),
            ),
        )
        assertFalse(r.usable)
        assertTrue(r.reason!!.contains("401"))
        assertTrue(r.reason!!.contains("refused the key"))
    }

    @Test
    fun `an unreadable key is never reported as a missing key`() {
        val r = BrainChoice.resolve(facts(key = false, model = "m", keyError = "Keystore error"))
        assertFalse(r.usable)
        assertTrue(r.label.contains("unreadable"))
        assertTrue(r.reason!!.contains("could not be read"))
    }

    @Test
    fun `a provider that is merely busy is still worth trying`() {
        val r = BrainChoice.resolve(
            facts(
                key = true,
                model = "m",
                exchange = BrainFacts.Exchange(
                    url = "https://x/v1/chat/completions",
                    model = "m",
                    authorizationSent = true,
                    code = 429,
                    body = "busy",
                    at = 3_000L,
                ),
            ),
        )
        assertTrue(r.usable)
    }

    @Test
    fun `nothing at all says plainly what to fix`() {
        val r = BrainChoice.resolve(facts())
        assertFalse(r.usable)
        assertTrue(r.label, r.label.contains("no key"))
        assertTrue(r.reason!!, r.reason!!.contains("no key"))
    }

    @Test
    fun `the newest exchange wins over an older probe`() {
        val r = BrainChoice.resolve(
            facts(
                key = true,
                model = "m",
                probe = ok200("VORV_KEY_OK", at = 1_000L),
                exchange = BrainFacts.Exchange(
                    url = "https://x/v1/chat/completions",
                    model = "m",
                    authorizationSent = true,
                    code = 404,
                    body = "not found",
                    at = 5_000L,
                ),
            ),
        )
        assertFalse(r.usable)
        assertTrue(r.reason!!.contains("404"))
    }
}
