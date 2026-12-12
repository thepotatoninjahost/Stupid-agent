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
        downloaded: Boolean = true,
        bytes: Long = 4_444_000_000L,
        expected: Long = 4_444_121_888L,
        engineError: String? = null,
        initError: String? = null,
        unit: String? = null,
        runtimeError: String? = null,
        abis: List<String> = listOf("arm64-v8a"),
        buildLabel: String = "v0.9.30+abc1234",
        localModelFile: String = "",
        localWindowTokens: Int = 0,
        lastPromptTokens: Int = 0,
    ) = BrainFacts(
        llmMode = "cloud",
        providerId = "openrouter",
        providerLabel = "OpenRouter",
        baseUrl = base,
        modelId = model,
        keyPresent = key,
        keyReadError = keyError,
        lastProbe = probe,
        lastExchange = exchange,
        localModelId = "omnicoder9b",
        localModelName = "Qwen2.5-Coder-7B-Instruct",
        localDownloaded = downloaded,
        localBytes = bytes,
        localExpectedBytes = expected,
        localEngineError = engineError,
        localInitError = initError,
        localComputeUnit = unit,
        lastRuntimeError = runtimeError,
        buildLabel = buildLabel,
        localModelFile = localModelFile,
        localWindowTokens = localWindowTokens,
        lastPromptTokens = lastPromptTokens,
        freeStorageBytes = 50_000_000_000L,
        abis = abis,
    )

    private fun check(f: BrainFacts, name: String) =
        BrainDoctor.diagnose(f).firstOrNull { it.name == name } ?: error("no check named $name")

    // A-164: the fields a failed local session actually fills were never
    // fixtures, so four diagnose rows never ran.
    @Test
    fun `a model engine that never started is reported as a failure`() {
        val c = check(facts(initError = "dlopen failed: library not found"), "model engine")
        assertEquals(State.FAIL, c.state)
        assertTrue(c.detail.contains("did not start"))
        assertTrue(c.detail.contains("dlopen failed"))
    }

    @Test
    fun `the compute unit is reported when the engine names one`() {
        val c = check(facts(unit = "Hexagon NPU"), "compute unit")
        assertEquals(State.OK, c.state)
        assertTrue(c.detail.contains("Hexagon NPU"))
    }

    @Test
    fun `the last chat error is quoted instead of claiming none`() {
        val c = check(facts(runtimeError = "stream ended before the first token"), "last chat error")
        assertEquals(State.FAIL, c.state)
        assertTrue(c.detail.contains("stream ended before the first token"))
    }

    @Test
    fun `a non-arm64 device is named as unable to run the local coder`() {
        val c = check(facts(abis = listOf("x86_64")), "device")
        assertEquals(State.FAIL, c.state)
        assertTrue(c.detail.contains("x86_64"))
        assertTrue(c.detail.contains("arm64-v8a"))
    }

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
    fun `a short download is called short, with both sizes`() {
        val c = check(facts(bytes = 2_000_000_000L), "on-phone coder")
        assertEquals(State.FAIL, c.state)
        assertTrue(c.detail.contains("4.4 GB"))
        assertTrue(c.detail.contains("2.0 GB"))
    }

    @Test
    fun `an engine build failure is reported with its text`() {
        val c = check(facts(engineError = "model file is not a GGUF"), "model engine")
        assertEquals(State.FAIL, c.state)
        assertTrue(c.detail.contains("GGUF"))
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
    fun `the build names itself, and a prompt with no room to answer is a failure`() {
        val healthy = BrainDoctor.diagnose(facts(buildLabel = "v0.9.30+abc1234"))
        assertTrue(healthy.any { it.name == "build" && it.detail.contains("v0.9.30+abc1234") })

        val nameless = BrainDoctor.diagnose(facts(buildLabel = ""))
        assertTrue(nameless.any { it.name == "build" && it.state == State.WARN })

        val tight = BrainDoctor.diagnose(
            facts(localModelFile = "omnicoder-9b-q4_0.gguf", localWindowTokens = 8192, lastPromptTokens = 8100),
        )
        assertTrue(tight.any { it.name == "prompt fits" && it.state == State.FAIL })

        val roomy = BrainDoctor.diagnose(
            facts(localModelFile = "omnicoder-9b-q4_0.gguf", localWindowTokens = 8192, lastPromptTokens = 2400),
        )
        assertTrue(roomy.any { it.name == "prompt fits" && it.state == State.OK })
        assertTrue(roomy.any { it.name == "model file" && it.detail == "omnicoder-9b-q4_0.gguf" })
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

    /**
     * #109: a purely local owner was shown red cloud rows for a cloud they
     * never use — the address check even FAILED a valid default route.
     */
    @Test
    fun `a purely local owner is not shown cloud failures`() {
        val local = facts(key = false).copy(llmMode = "local")
        val checks = BrainDoctor.diagnose(local)

        assertTrue("cloud checks must not run in local mode", checks.none { it.name == "key" })
        assertTrue(checks.none { it.name == "address" })
        assertTrue(checks.none { it.name == "model" })
        assertTrue(checks.any { it.name == "cloud" && it.state == State.OK })
        assertTrue(
            "the cloud row says why it is not shown",
            checks.first { it.name == "cloud" }.detail.contains("not in use"),
        )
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
