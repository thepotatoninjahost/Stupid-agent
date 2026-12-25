package host.vorv.llm

import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * v0.7.0 — FallbackLlm unit tests (pure JVM, no Android, no network).
 *
 * These lock down the three honesty rules of the hybrid engine:
 *  1. Cloud failure with a TRANSIENT cause (network/5xx/exhausted retries)
 *     reruns the step on the offline engine — the task survives.
 *  2. AUTH failures never fall back — a broken key must stay visible.
 *  3. Cancellation (STOP button / timeout) never falls back.
 * Plus the pairing-safe compaction contract for the small local context.
 */
class FallbackLlmTest {

    private class FakeLlm(
        override val label: String,
        override val contextTokenBudget: Int = 100_000,
        private val rosterBudget: Int? = null,
        private val behavior: suspend () -> Llm.LlmResponse,
    ) : Llm {
        val received = mutableListOf<List<Llm.Message>>()
        val budgetAsks = mutableListOf<Int>()
        /** #107: the order of prepare() and promptBudget() for this engine. */
        val budgetSequence = mutableListOf<String>()

        override suspend fun prepare() {
            budgetSequence.add("prepare")
        }
        var calls = 0
            private set

        override fun promptBudget(tools: List<Llm.ToolSpec>): Int {
            budgetSequence.add("budget")
            budgetAsks.add(tools.size)
            return rosterBudget ?: contextTokenBudget
        }

        override suspend fun step(messages: List<Llm.Message>, tools: List<Llm.ToolSpec>): Llm.LlmResponse {
            calls++
            received.add(messages)
            return behavior()
        }
    }

    private fun text(content: String) = Llm.LlmResponse.Text(content, done = true)

    private fun msg(role: String, content: String, calls: List<Llm.ToolCall> = emptyList()) =
        Llm.Message(role, content, calls)

    // ------------------------------------------------------------ behavior

    @Test
    fun `primary success answers directly and never touches the secondary`() = runTest {
        val secondary = FakeLlm("local") { text("secondary") }
        val fb = FallbackLlm(FakeLlm("cloud") { text("cloud answer") }, secondary)

        val resp = fb.step(listOf(msg("user", "hi")), emptyList())

        assertEquals("cloud answer", (resp as Llm.LlmResponse.Text).content)
        assertEquals("cloud", fb.lastEngineUsed)
        assertEquals(0, secondary.calls)
    }

    @Test
    fun `transient cloud failure falls back and reports the real reason`() = runTest {
        val secondary = FakeLlm("local") { text("offline answer") }
        var switchReason: String? = null
        var switchTo: String? = null
        val fb = FallbackLlm(
            FakeLlm("cloud") { throw RuntimeException("LLM call failed after 4 attempts: HTTP 529: timeout") },
            secondary,
        )
        fb.onEngineSwitch = { _, to, reason -> switchTo = to; switchReason = reason }

        val resp = fb.step(listOf(msg("user", "hi")), emptyList())

        assertEquals("offline answer", (resp as Llm.LlmResponse.Text).content)
        assertEquals("local", fb.lastEngineUsed)
        assertEquals(1, secondary.calls)
        assertEquals("local", switchTo)
        assertTrue(switchReason!!.contains("HTTP 529"))
    }

    @Test
    fun `the fallback compacts to the secondary's roster-aware budget`() = runTest {
        // The local engine's real budget on the 16384 window with a 24-tool
        // roster is ~9500 tokens, not the flat 100 000. The old code compacted
        // to contextTokenBudget, so a 16 000-token history passed through
        // untouched and then overflowed the window it was "compacted" for.
        val secondary = FakeLlm(
            "local",
            contextTokenBudget = 100_000,
            rosterBudget = 9_500,
        ) { text("offline answer") }
        val primary = FakeLlm("cloud") { throw RuntimeException("HTTP 529: busy") }
        val fb = FallbackLlm(primary, secondary)
        val history = listOf(msg("system", "SYS")) +
            (1..40).map { msg("user", "payload $it ".repeat(150)) }

        fb.step(history, List(24) { Llm.ToolSpec("t$it", "does $it", JsonObject()) })

        assertEquals(listOf(24), secondary.budgetAsks)
        val compacted = secondary.received.single()
        val tokens = compacted.sumOf { it.content.length } / 4
        assertTrue(
            "the secondary must receive a prompt inside its own budget, was ~$tokens tokens",
            tokens <= 9_500,
        )
        assertEquals("system", compacted.first().role)
    }

    @Test
    fun `auth failures propagate and never silently switch engines`() = runTest {
        val secondary = FakeLlm("local") { text("should not run") }
        var switched = false
        val fb = FallbackLlm(
            FakeLlm("cloud") { throw RuntimeException("LLM HTTP 401: {\"error\":{\"message\":\"Invalid API key\"}}") },
            secondary,
        )
        fb.onEngineSwitch = { _, _, _ -> switched = true }

        val thrown = runCatching { fb.step(listOf(msg("user", "hi")), emptyList()) }.exceptionOrNull()

        assertTrue(thrown is RuntimeException)
        assertTrue(thrown!!.message!!.contains("401"))
        assertEquals(0, secondary.calls)
        assertFalse(switched)
    }

    @Test
    fun `cancellation propagates without fallback`() = runTest {
        val secondary = FakeLlm("local") { text("should not run") }
        val fb = FallbackLlm(
            FakeLlm("cloud") { throw CancellationException("user pressed STOP") },
            secondary,
        )

        val thrown = runCatching { fb.step(listOf(msg("user", "hi")), emptyList()) }.exceptionOrNull()

        assertTrue(thrown is CancellationException)
        assertEquals(0, secondary.calls)
    }

    @Test
    fun `budget and label come from the primary engine`() {
        val primary = FakeLlm("cloud", contextTokenBudget = 100_000) { text("x") }
        val secondary = FakeLlm("local", contextTokenBudget = 1_800) { text("x") }
        val fb = FallbackLlm(primary, secondary)

        assertEquals(100_000, fb.contextTokenBudget)
        assertEquals("cloud → local", fb.label)
    }

    // ------------------------------------------------------------ compaction

    @Test
    fun `history under budget passes through unchanged`() {
        val messages = listOf(
            msg("system", "You are Vorv."),
            msg("user", "hello"),
            msg("assistant", "hi"),
        )
        assertSame(messages, FallbackLlm.compactFor(messages, 10_000))
    }

    @Test
    fun `compaction keeps the system message and the newest turns`() {
        val messages = buildList {
            add(msg("system", "SYS-IDENTITY"))
            repeat(30) { i -> add(msg("user", "question $i ".repeat(20))) }
            add(msg("user", "THE-CURRENT-QUESTION"))
        }

        val out = FallbackLlm.compactFor(messages, 200) // ~600 chars

        assertEquals("system", out.first().role)
        assertEquals("SYS-IDENTITY", out.first().content)
        assertEquals("THE-CURRENT-QUESTION", out.last().content)
        assertTrue("compaction must actually drop old turns", out.size < messages.size)
        val size = out.sumOf { it.content.length + it.toolCalls.sumOf { c -> c.arguments.length + c.name.length } }
        assertTrue("output must fit budget chars", size <= 200 * 3 + 1)
    }

    /**
     * #93: the system message is prepended after compaction, so it must be
     * removed from the window wherever it sits. The old condition only did so
     * when it was first; a system message in a later position was kept in
     * `rest` and then sent twice.
     */
    /**
     * #107: the secondary's budget was asked BEFORE prepare() loaded it, so a
     * 16384-token engine was compacted for the 4096-token pre-load guess and
     * most of the history was thrown away on every fallback.
     */
    @Test
    fun `the secondary is prepared before its budget is asked`() = runTest {
        val secondary = FakeLlm("local", rosterBudget = 9_000) { text("offline") }
        val fb = FallbackLlm(FakeLlm("cloud") { throw RuntimeException("HTTP 529: busy") }, secondary)

        fb.step(listOf(msg("user", "hi")), emptyList())

        assertEquals(listOf("prepare", "budget"), secondary.budgetSequence)
    }

    @Test
    fun `a system message in a later position is sent once`() {
        val messages = listOf(
            msg("user", "oldest turn ".repeat(50)),
            msg("system", "SYS-MID"),
            msg("user", "recent a"),
            msg("user", "recent b"),
        )

        val out = FallbackLlm.compactFor(messages, 40) // 120 chars: forces a window

        assertEquals(
            "the system message must appear exactly once, was: ${out.map { it.role }}",
            1,
            out.count { it.role == "system" },
        )
        assertEquals("SYS-MID", out.first().content)
        assertEquals("system", out.first().role)
    }

    @Test
    fun `compaction never starts with an orphaned tool result`() {
        val toolCall = Llm.ToolCall("id1", "file_read", "{\"path\":\"a.txt\"}")
        val messages = buildList {
            add(msg("system", "SYS"))
            add(msg("user", "read a.txt please"))
            add(msg("assistant", "", listOf(toolCall)))
            add(Llm.Message("tool", "file contents here", toolCallId = "id1"))
            add(msg("user", "now summarize THE-POINT"))
        }

        // Budget tuned so the window would otherwise open on the tool result.
        val out = FallbackLlm.compactFor(messages, 16)

        assertNotEquals("tool", out.first { it.role != "system" }.role)
        assertTrue(out.any { it.content.contains("THE-POINT") })
    }

    @Test
    fun `compaction keeps a tool call together with its result`() {
        val toolCall = Llm.ToolCall("id1", "file_read", "{\"path\":\"a.txt\"}")
        val messages = buildList {
            add(msg("system", "SYS"))
            add(msg("user", "read a.txt please"))
            add(msg("assistant", "", listOf(toolCall)))
            add(Llm.Message("tool", "RESULT-BODY", toolCallId = "id1"))
        }

        val out = FallbackLlm.compactFor(messages, 100)

        // The assistant tool-call and its result both survive — never split.
        val hasCall = out.any { it.role == "assistant" && it.toolCalls.any { c -> c.id == "id1" } }
        val hasResult = out.any { it.role == "tool" && it.toolCallId == "id1" }
        assertTrue("tool call kept", hasCall)
        assertTrue("tool result kept", hasResult)
    }

    // A-168: with a budget too small for any single message, the window is
    // rebuilt around the newest message. When that message is a tool result,
    // the assistant call that requested it must come too, or the request
    // opens with an orphan role="tool" the API rejects.
    @Test
    fun `a degenerate budget keeps the assistant call with its tool result`() {
        val call = Llm.ToolCall("id1", "file_read", "{\"path\":\"a.txt\"}")
        val messages = listOf(
            msg("system", "SYS"),
            msg("user", "read a.txt"),
            msg("assistant", "", listOf(call)),
            Llm.Message("tool", "BODY", toolCallId = "id1"),
        )

        val out = FallbackLlm.compactFor(messages, 1)

        assertEquals(
            "the smallest valid exchange is the call and its result",
            listOf("system", "assistant", "tool"),
            out.map { it.role },
        )
        assertTrue("the kept assistant message must be the caller", out[1].toolCalls.any { it.id == "id1" })
        assertEquals("id1", out[2].toolCallId)
    }

    @Test
    fun `a degenerate budget never opens with an orphan tool result`() {
        val messages = listOf(
            msg("system", "SYS"),
            msg("user", "u"),
            Llm.Message("tool", "BODY", toolCallId = "missing"),
        )

        val out = FallbackLlm.compactFor(messages, 1)

        assertEquals("nothing valid to send but the system prompt", listOf("system"), out.map { it.role })
        assertTrue(out.none { it.role == "tool" })
    }

    // ------------------------------------------------------- no catalogue

    @Test
    fun `a cloud engine with no model name is refused, not sent`() {
        try {
            CloudLlm(apiKey = "k", baseUrl = "https://example.test/v1", modelName = "")
            fail("a blank model id must never build a request")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("needs a model name"))
        }
    }

    // ------------------------------------- local prompt too long → online rescue

    @Test
    fun `a local prompt-too-long failure finishes the step on the online provider`() = runTest {
        val online = FakeLlm("cloud") { text("online answer") }
        val local = FakeLlm("OmniCoder-9B (NPU, offline)", rosterBudget = 11_500) {
            throw IllegalStateException("GenieX said: LLM generate failed: Input prompt too long")
        }
        var switchedFrom: String? = null
        var switchedTo: String? = null
        var switchedReason: String? = null
        val fb = FallbackLlm(local, online, fallbackWhen = { it.isPromptTooLargeError() })
        fb.onEngineSwitch = { from, to, reason ->
            switchedFrom = from; switchedTo = to; switchedReason = reason
        }

        val resp = fb.step(
            listOf(msg("system", "SYS"), msg("user", "continue")),
            List(25) { Llm.ToolSpec("tool_$it", "desc", JsonObject()) },
        )

        assertEquals("online answer", (resp as Llm.LlmResponse.Text).content)
        assertEquals("cloud", fb.lastEngineUsed)
        assertEquals("OmniCoder-9B (NPU, offline)", switchedFrom)
        assertEquals("cloud", switchedTo)
        assertTrue(switchedReason!!.contains("Input prompt too long"))
        assertEquals(1, local.calls)
        assertEquals(1, online.calls)
    }

    @Test
    fun `a local prompt budget is delegated by the wrapper`() = runTest {
        val online = FakeLlm("cloud") { text("online") }
        val local = FakeLlm("OmniCoder-9B (NPU, offline)", rosterBudget = 11_500) { text("local") }
        val fb = FallbackLlm(local, online, fallbackWhen = { it.isPromptTooLargeError() })
        val tools = List(25) { Llm.ToolSpec("tool_$it", "desc", JsonObject()) }

        assertEquals(11_500, fb.promptBudget(tools))
        assertEquals(listOf(25), local.budgetAsks)
    }

    @Test
    fun `a local failure that is not prompt-too-long does not switch when the predicate is narrow`() = runTest {
        val online = FakeLlm("cloud") { text("online") }
        val local = FakeLlm("OmniCoder-9B (NPU, offline)") {
            throw IllegalStateException("the engine wedged")
        }
        val fb = FallbackLlm(local, online, fallbackWhen = { it.isPromptTooLargeError() })

        val thrown = runCatching {
            fb.step(listOf(msg("user", "hi")), emptyList())
        }.exceptionOrNull()

        assertTrue(thrown is IllegalStateException)
        assertTrue(thrown!!.message!!.contains("wedged"))
        assertEquals(0, online.calls)
    }

    @Test
    fun `preparing the wrapper prepares the primary local engine`() = runTest {
        val online = FakeLlm("cloud") { text("online") }
        val local = FakeLlm("OmniCoder-9B (NPU, offline)") { text("local") }
        val fb = FallbackLlm(local, online, fallbackWhen = { it.isPromptTooLargeError() })

        fb.prepare()

        assertEquals(listOf("prepare"), local.budgetSequence)
    }

    @Test
    fun `auth error classifier matches the provider error shapes`() {
        assertTrue(FallbackLlm.isAuthError(RuntimeException("LLM HTTP 401: unauthorized")))
        assertTrue(FallbackLlm.isAuthError(RuntimeException("LLM HTTP 403: Forbidden")))
        assertTrue(FallbackLlm.isAuthError(RuntimeException("Authorization Token invalid, please check")))
        assertFalse(FallbackLlm.isAuthError(RuntimeException("LLM call failed after 4 attempts: HTTP 529")))
        assertFalse(FallbackLlm.isAuthError(RuntimeException("LLM HTTP 404: model not found")))
    }
}

/** JUnit4 ships assertNotEquals only in 4.13+; tiny local shim for clarity. */
private fun assertNotEquals(unexpected: Any, actual: Any) {
    if (unexpected == actual) {
        throw AssertionError("expected not to equal <$unexpected> but was equal")
    }
}
