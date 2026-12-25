package host.vorv.llm

import host.vorv.llm.BrainDoctor.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 0.9.18 — every failure the owner saw must name itself and its remedy. */
class BrainDoctorTest {

    private fun facts(
        key: Boolean = true,
        keyError: String? = null,
        base: String = "https://openrouter.ai/api/v1",
        model: String = "openrouter/free",
        probe: BrainFacts.Exchange? = null,
        exchange: BrainFacts.Exchange? = null,
        buildLabel: String = "v0.9.30+abc1234",
    ) = BrainFacts(
        providerId = "openrouter",
        providerLabel = "OpenRouter",
        baseUrl = base,
        modelId = model,
        keyPresent = key,
        keyReadError = keyError,
        lastProbe = probe,
        lastExchange = exchange,
        buildLabel = buildLabel,
        freeStorageBytes = 50_000_000_000L,
    )

    private fun check(f: BrainFacts, name: String) =
        BrainDoctor.diagnose(f).firstOrNull { it.name == name } ?: error("no check named $name")

    @Test
    fun `an empty 200 is reported with what the provider sent, never called retired`() {
        val c = check(
            facts(
                probe = BrainFacts.Exchange(
                    url = "https://openrouter.ai/api/v1/chat/completions",
                    model = "qwen/qwen3-coder-next",
                    authorizationSent = true,
                    code = 200,
                    body = """{"choices":[{"message":{"content":""},"finish_reason":"length"}]}""",
                ),
            ),
            "last test",
        )
        assertEquals(State.FAIL, c.state)
        assertTrue(c.detail.contains("finish_reason=length"))
        assertFalse(c.detail.contains("retired"))
    }

    @Test
    fun `a reply that is a tool call counts as an answer, not as a dead model`() {
        // Reproduced against OpenRouter with qwen/qwen3-coder-next and a tool
        // list: content is null and the work is in tool_calls. The old check
        // read that as "no text" and blamed the model.
        val e = BrainFacts.Exchange(
            url = "https://openrouter.ai/api/v1/chat/completions",
            model = "qwen/qwen3-coder-next",
            authorizationSent = true,
            code = 200,
            body = """{"choices":[{"message":{"role":"assistant","content":null,"tool_calls":[""" +
                """{"id":"c1","type":"function","function":{"name":"shell","arguments":"{\"cmd\":\"ls\"}"}}]},""" +
                """"finish_reason":"tool_calls"}]}""",
            toolsSent = true,
        )
        assertTrue(e.answered)
        assertTrue(BrainDoctor.diagnose(facts(exchange = e)).none { it.name == "last request" })
    }

    @Test
    fun `a key that the store could not read is not called missing`() {
        val c = check(facts(key = false, keyError = "Keystore error"), "key")
        assertEquals(State.FAIL, c.state)
        assertTrue(c.detail.contains("could not be read"))
        assertTrue(c.remedy!!.contains("enter the key"))
    }

    @Test
    fun `a wrong address is caught before any request`() {
        val c = check(facts(base = "openrouter.ai/api/v1"), "address")
        assertEquals(State.FAIL, c.state)
        assertTrue(c.detail.contains("https://"))
    }

    @Test
    fun `a healthy brain is all OK`() {
        val checks = BrainDoctor.diagnose(
            facts(
                probe = BrainFacts.Exchange(
                    url = "https://openrouter.ai/api/v1/chat/completions",
                    model = "openrouter/free",
                    authorizationSent = true,
                    code = 200,
                    body = """{"choices":[{"message":{"content":"VORV_KEY_OK"}}]}""",
                ),
            ),
        )
        assertTrue(checks.none { it.state == State.FAIL })
        assertTrue(BrainDoctor.report(facts()).startsWith("Vorv brain health"))
    }

    @Test
    fun `the build names itself, and a nameless build warns`() {
        val healthy = BrainDoctor.diagnose(facts(buildLabel = "v0.9.30+abc1234"))
        assertTrue(healthy.any { it.name == "build" && it.detail.contains("v0.9.30+abc1234") })

        val nameless = BrainDoctor.diagnose(facts(buildLabel = ""))
        assertTrue(nameless.any { it.name == "build" && it.state == State.WARN })
    }

    /**
     * #108: a blank address is the documented default route (BrainTarget
     * resolves it to OpenRouter). The doctor used to report it as a FAIL and
     * tell the owner to pick a provider that was already chosen.
     */
    @Test
    fun `a blank address is the default route, not a failure`() {
        val c = check(facts(base = ""), "address")
        assertEquals(State.OK, c.state)
        assertTrue(c.detail, c.detail.contains("default"))
        assertTrue(c.detail, c.detail.contains("OpenRouter"))
    }

    @Test
    fun `a request that went out without the key header is a bug, and is named`() {
        val c = check(
            facts(
                exchange = BrainFacts.Exchange(
                    url = "https://openrouter.ai/api/v1/chat/completions",
                    model = "openrouter/free",
                    authorizationSent = false,
                    code = 401,
                    body = "Missing Authentication header",
                ),
            ),
            "last request",
        )
        assertEquals(State.FAIL, c.state)
        assertTrue(c.detail.contains("WITHOUT the key header"))
    }
}
