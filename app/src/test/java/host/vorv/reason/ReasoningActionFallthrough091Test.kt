package host.vorv.reason

import com.google.gson.JsonObject
import host.vorv.kernel.KernelApi
import host.vorv.kernel.KernelEventSink
import host.vorv.kernel.ToolExecutor
import host.vorv.llm.Llm
import host.vorv.tools.Tool
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 0.9.91: a request to DO something is never answered by the controller.
 *
 * The controller works from proof in the belief store, and "delete the wifi
 * scanner" is not a question the store can settle. Answering it — or
 * stopping it as "contradictory" — left the owner's work undone with
 * nothing run and no model ever asked.
 *
 * Such a request now falls through to the full model/tool kernel. A
 * controller that calls a TOOL directly is still allowed: that does the
 * work.
 */
class ReasoningActionFallthrough091Test {

    @get:Rule
    val tmp = TemporaryFolder()

    private class FakeSink : KernelEventSink {
        override suspend fun logEpisode(kind: String, summary: String, detailsJson: String) {}
        override suspend fun insertToolCall(call: host.vorv.data.entity.ToolCall) {}
        override suspend fun recordSkillResult(toolName: String, ok: Boolean) {}
        override suspend fun setTaskIterations(taskId: String, iterations: Int) {}
    }

    private class FakeWrapped(private val answer: String = "delegated answer") : KernelApi {
        var calls = 0
        private val flow = MutableSharedFlow<host.vorv.kernel.TraceStep>()
        override val trace: SharedFlow<host.vorv.kernel.TraceStep> = flow
        override suspend fun emitTelemetry(tokensPerSecond: Float, generateMs: Long, engine: String) {}
        override suspend fun run(
            taskId: String,
            prompt: String,
            llm: Llm,
            workspaceUri: String?,
            confirm: (suspend (String) -> Boolean)?,
            decide: (suspend (String) -> host.vorv.agent.ConsentDecision)?,
            decidePlan: (suspend (host.vorv.agent.ConsentRequest) -> host.vorv.agent.ConsentDecision)?,
        ): KernelApi.TaskResult {
            calls++
            return KernelApi.TaskResult(true, answer, 1, emptyList(), 0)
        }
    }

    private class NoLlm : Llm {
        override val label = "must-not-run"
        override suspend fun step(messages: List<Llm.Message>, tools: List<Llm.ToolSpec>): Llm.LlmResponse {
            error("the model must not be called for this test")
        }
    }

    private fun kernel(core: ReasoningCore, wrapped: KernelApi, tools: List<Tool> = emptyList()) =
        ReasoningKernel(wrapped, core, tools, ToolExecutor(tools, FakeSink(), tmp.newFolder("out")), null, FakeSink())

    /**
     * The order and the question live in the SAME message. The controller can
     * settle the question from proof; the order it cannot. The order must
     * still be carried out, so the request must reach the model kernel.
     */
    @Test
    fun `a message that also orders something is not answered by the controller`() = runTest {
        val core = ReasoningCore()
        core.ingestUserMessage("The spare key is in the red drawer.", now = 1_000L)
        val wrapped = FakeWrapped("the notes were deleted")

        val result = kernel(core, wrapped).run(
            "t-order",
            "where is the spare key\n\nalso delete the old notes",
            NoLlm(), null, null, null, null,
        )

        assertEquals("the request must reach the model kernel", 1, wrapped.calls)
        assertEquals("the notes were deleted", result.answer)
    }

    /**
     * A plain question is still answered from proof, without a model call.
     * The fall-through must not swallow ordinary questions.
     */
    @Test
    fun `a plain question is still answered from proof`() = runTest {
        val core = ReasoningCore()
        core.ingestUserMessage("The spare key is in the red drawer.", now = 1_000L)
        val wrapped = FakeWrapped()

        val result = kernel(core, wrapped).run(
            "t-question",
            "Where is the spare key?",
            NoLlm(), null, null, null, null,
        )

        assertTrue(result.answer, result.ok)
        assertTrue("the proof must answer: ${result.answer}", result.answer.contains("red drawer"))
        assertEquals("no model call for a proven question", 0, wrapped.calls)
    }

    /**
     * The classifier itself: an order is an order, a statement about a
     * subject is not.
     */
    @Test
    fun `the classifier tells an order from a statement`() {
        assertTrue(
            "an order is an order",
            host.vorv.kernel.CognitiveKernel.looksLikeActionRequest("delete the old notes"),
        )
        assertTrue(
            "an order with a lead-in is an order",
            host.vorv.kernel.CognitiveKernel.looksLikeActionRequest("please delete the old notes"),
        )
        assertTrue(
            "the second paragraph of the message counts too",
            host.vorv.kernel.CognitiveKernel.looksLikeActionRequest(
                "where is the spare key\n\nalso delete the old notes",
            ),
        )
        assertTrue(
            "a question is not an order",
            !host.vorv.kernel.CognitiveKernel.looksLikeActionRequest("Where is the spare key?"),
        )
        assertTrue(
            "a statement about a subject is not an order",
            !host.vorv.kernel.CognitiveKernel.looksLikeActionRequest("the app runs slowly"),
        )
    }
}
