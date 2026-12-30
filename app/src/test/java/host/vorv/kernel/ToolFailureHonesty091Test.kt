package host.vorv.kernel

import com.google.gson.JsonObject
import host.vorv.data.entity.ToolCall
import host.vorv.llm.Llm
import host.vorv.tools.FailureReason
import host.vorv.tools.Tool
import host.vorv.tools.ToolContext
import host.vorv.tools.ToolResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 0.9.91: the kernel's own honesty about failures and refusals.
 *
 * Four claims, each of which was false before:
 *
 *  1. a tool that throws an exception WITHOUT a message must not report
 *     "null" — the owner must be told what actually went wrong;
 *  2. a tool that runs out of time INSIDE its own run() is a tool failure,
 *     not "the owner pressed STOP";
 *  3. the owner's own refusal of a consent plan is not the model's failure,
 *     so it must not be counted as one;
 *  4. a refusal the model does not react to is stuck — but an IDENTICAL
 *     repeat belongs to the repeat breaker, which gives the model one
 *     correction first.
 */
class ToolFailureHonesty091Test {

    @get:Rule
    val tmp = TemporaryFolder()

    private class FakeSink : KernelEventSink {
        val calls = mutableListOf<ToolCall>()
        override suspend fun logEpisode(kind: String, summary: String, detailsJson: String) {}
        override suspend fun insertToolCall(call: ToolCall) { calls += call }
        override suspend fun recordSkillResult(toolName: String, ok: Boolean) {}
        override suspend fun setTaskIterations(taskId: String, iterations: Int) {}
    }

    private class Throwing(
        override val name: String = "boom",
        override val description: String = "throws",
        private val body: suspend (JsonObject, ToolContext) -> ToolResult,
    ) : Tool {
        override fun schema() = JsonObject().apply { addProperty("type", "object") }
        override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult = body(input, ctx)
    }

    private fun executor(tools: List<Tool>, sink: FakeSink) =
        ToolExecutor(tools, sink, tmp.newFolder("out"))

    /**
     * Claim 1: an exception with no message must not be reported as "null".
     *
     * `IllegalStateException()` has a null message, and the old code stored
     * `e.message` raw, so the tool result read "error: null" — a failure
     * report that named no cause at all.
     */
    @Test
    fun `a tool exception without a message names its type and never says null`() = runTest {
        val sink = FakeSink()
        val tool = Throwing { _, _ -> throw IllegalStateException() }
        val outcome = executor(listOf(tool), sink).execute(
            request = Llm.ToolCall("c1", "boom", "{}"),
            taskId = "t1",
            iteration = 1,
            callIndex = 1,
            workspaceUri = null,
        )

        val error = outcome.result!!.error
        assertNotNull("the failure must say something", error)
        assertFalse("a failure must never read 'null': $error", error!!.contains("null"))
        assertEquals("IllegalStateException", error)
        assertTrue(
            "the model must be told too: ${outcome.toolMessage.content}",
            outcome.toolMessage.content.contains("IllegalStateException"),
        )
    }

    /**
     * Claim 1: an exception WITH a message keeps that message, so the owner
     * sees what the tool said and not a Java class name.
     */
    @Test
    fun `a tool exception with a message keeps the message`() = runTest {
        val sink = FakeSink()
        val tool = Throwing { _, _ -> throw IllegalStateException("the disk is full") }
        val outcome = executor(listOf(tool), sink).execute(
            request = Llm.ToolCall("c1", "boom", "{}"),
            taskId = "t1",
            iteration = 1,
            callIndex = 1,
            workspaceUri = null,
        )

        assertEquals("the disk is full", outcome.result!!.error)
        assertTrue(sink.calls.single().errorMessage!!.contains("the disk is full"))
    }

    /** The reason helper itself, so the rule is pinned in one place. */
    @Test
    fun `the detail helper keeps a message and falls back to the type`() {
        assertEquals("boom", FailureReason.detail(IllegalStateException("boom")))
        assertEquals("IllegalStateException", FailureReason.detail(IllegalStateException()))
    }

    /**
     * Claim 2: a tool that runs out of time inside its own run() is a TOOL
     * failure.
     *
     * A TimeoutCancellationException is a CancellationException, so the old
     * code let it reach the kernel's "the owner pressed STOP" handler: the
     * task was reported as stopped by the owner when nobody stopped it.
     */
    @Test
    fun `a timeout inside a tool is a tool failure and not the owner stopping`() = runTest {
        val sink = FakeSink()
        val tool = Throwing { _, _ ->
            withTimeout(1L) { delay(5_000L) }
            ToolResult(true, "never", 0)
        }
        val outcome = executor(listOf(tool), sink).execute(
            request = Llm.ToolCall("c1", "boom", "{}"),
            taskId = "t1",
            iteration = 1,
            callIndex = 1,
            workspaceUri = null,
        )

        assertEquals(ToolExecutor.Kind.EXECUTED, outcome.kind)
        assertFalse("an inner timeout is a failure", outcome.result!!.ok)
        assertTrue(
            "the reason must name the timeout: ${outcome.result!!.error}",
            outcome.result!!.error!!.contains("timed out"),
        )
        assertFalse(
            "an inner timeout is NOT the owner refusing: ${outcome.ownerRefused}",
            outcome.ownerRefused,
        )
    }

    /**
     * Claim 3: the owner's own refusal is recorded as such, so the kernel
     * does not blame the model for the owner's answer.
     */
    @Test
    fun `an owner refusal is recorded as the owner's answer and not a model failure`() = runTest {
        val sink = FakeSink()
        // The tool asks the owner, the owner says no. The bridge is the only
        // thing that knows the answer, so the executor has to watch it.
        val tool = Throwing { _, ctx ->
            val answer = ctx.decide?.invoke("may I delete this?")
            ToolResult(false, "not done: $answer", 0)
        }
        val outcome = executor(listOf(tool), sink).execute(
            request = Llm.ToolCall("c1", "boom", "{}"),
            taskId = "t1",
            iteration = 1,
            callIndex = 1,
            workspaceUri = null,
            decide = { host.vorv.agent.ConsentDecision.DENIED },
        )

        assertTrue("the owner refused, so the owner refused", outcome.ownerRefused)
    }

    @Test
    fun `an allowed consent is not an owner refusal`() = runTest {
        val sink = FakeSink()
        val tool = Throwing { _, ctx ->
            ctx.decide?.invoke("may I delete this?")
            ToolResult(true, "ran", 1)
        }
        val outcome = executor(listOf(tool), sink).execute(
            request = Llm.ToolCall("c1", "boom", "{}"),
            taskId = "t1",
            iteration = 1,
            callIndex = 1,
            workspaceUri = null,
            decide = { host.vorv.agent.ConsentDecision.ALLOWED },
        )

        assertFalse(outcome.ownerRefused)
    }

    /**
     * Claim 4: the ledger counts a refusal the model does not react to.
     *
     * The counter is per TOOL, so a model that asks for a tool that is not
     * there over and over — with a different input each time, so every call
     * looks new to a per-signature count — is caught.
     */
    @Test
    fun `a tool refused again with a changed input is counted`() {
        val ledger = CallLedger()
        assertFalse("the first refusal is not stuck", ledger.rejected("ghost", "ghost\u0000a"))
        assertFalse("the second is not stuck either", ledger.rejected("ghost", "ghost\u0000b"))
        assertTrue(
            "the third refusal of the same impossible tool is stuck",
            ledger.rejected("ghost", "ghost\u0000c"),
        )
    }

    /**
     * Claim 4: an IDENTICAL repeat is NOT counted here.
     *
     * The repeat breaker owns that case and owns it better: it gives the
     * model one correction before it stops. Two counters for one mistake
     * would stop the task before the correction could happen.
     */
    @Test
    fun `an identical repeat is left to the repeat breaker`() {
        val ledger = CallLedger()
        var stuck = false
        repeat(10) { stuck = ledger.rejected("ghost", "ghost\u0000same") || stuck }
        assertFalse(
            "the identical repeat must not count here — the repeat breaker owns it",
            stuck,
        )
    }

    /**
     * Claim 4: the ledger is per tool. A refusal of one tool must not make a
     * refusal of another tool look like a pattern.
     */
    @Test
    fun `the ledger counts each tool on its own`() {
        val ledger = CallLedger()
        ledger.rejected("alpha", "alpha\u00001")
        ledger.rejected("alpha", "alpha\u00002")
        assertFalse(
            "a refusal of one tool must not count for another",
            ledger.rejected("beta", "beta\u00001"),
        )
    }
}
