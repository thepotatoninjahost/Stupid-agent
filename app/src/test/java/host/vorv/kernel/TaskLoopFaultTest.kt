package host.vorv.kernel

import com.google.gson.JsonObject
import host.vorv.data.entity.ToolCall
import host.vorv.llm.Llm
import host.vorv.tools.Tool
import host.vorv.tools.ToolContext
import host.vorv.tools.ToolResult
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 0.9.48: a task such as "why did you crash?" stayed IN_PROGRESS for many
 * iterations because a repeated tool call that was rejected before execution
 * (unknown tool, invalid arguments or per-tool rate limit) bypassed the
 * identical-call breaker. The kernel answered each rejection and asked the
 * model again forever, increasing the iteration count and never finishing.
 */
class TaskLoopFaultTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class FakeLlm(private val script: List<Llm.LlmResponse>) : Llm {
        override val label = "fake"
        private var i = 0
        override suspend fun step(
            messages: List<Llm.Message>,
            tools: List<Llm.ToolSpec>,
        ): Llm.LlmResponse = script[i++]
    }

    private class QuietSink : KernelEventSink {
        override suspend fun logEpisode(kind: String, summary: String, detailsJson: String) = Unit
        override suspend fun insertToolCall(call: ToolCall) = Unit
        override suspend fun recordSkillResult(toolName: String, ok: Boolean) = Unit
        override suspend fun setTaskIterations(taskId: String, iterations: Int) = Unit
    }

    private fun toolUse(name: String, args: String = "{}") = Llm.LlmResponse.ToolUse(
        toolCalls = listOf(Llm.ToolCall(id = "call-1", name = name, arguments = args)),
        reasoning = "need $name",
    )

    private class ZeroBudgetTool(override val name: String) : Tool {
        override val description = "fake $name"
        override val maxCallsPerTask = 0
        override fun schema() = JsonObject().apply { addProperty("type", "object") }
        override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult =
            ToolResult(true, "ran", 1)
    }

    @Test
    fun `repeated unknown tool calls stop and ask instead of spinning`() = runTest {
        val llm = FakeLlm(
            List(8) { toolUse("does_not_exist", """{"x":"same"}""") } +
                Llm.LlmResponse.Text("never reached", done = true),
        )
        val result = CognitiveKernel(QuietSink(), emptyList(), tmp.newFolder("unknown"))
            .run("t-unknown", "why did you crash?", llm, null)

        assertFalse("the kernel must not finish as if the task succeeded", result.ok)
        assertEquals("stuck_repeating", result.error)
        assertTrue("it must ask the owner: ${result.answer}", result.answer.contains("Do you want me to continue"))
        // 0.9.90: the model gets ONE correction round before the task stops
        // (it is told it is looping and asked to change its approach), so the
        // breaker now fires on the 6th round instead of the 5th. It must
        // still stop far short of the 8 scripted rounds.
        assertTrue("it must stop at the breaker, not run all 8 rounds: ${result.iterations}", result.iterations <= 6)
    }

    @Test
    fun `alternating rate-limited calls stop instead of spinning`() = runTest {
        val tools = listOf(ZeroBudgetTool("alpha"), ZeroBudgetTool("beta"), ZeroBudgetTool("gamma"))
        val llm = FakeLlm(
            listOf(
                toolUse("alpha"), toolUse("beta"), toolUse("gamma"),
                toolUse("alpha"), toolUse("beta"), toolUse("gamma"),
            ) + Llm.LlmResponse.Text("never reached", done = true),
        )
        val result = CognitiveKernel(QuietSink(), tools, tmp.newFolder("limited"))
            .run("t-limited", "why did you crash?", llm, null)

        assertFalse(result.ok)
        assertTrue(
            "the stop must say the model stopped instead of showing a fake answer: ${result.answer}",
            result.answer.contains("stopped") || result.answer.contains("Do you want me to continue?"),
        )
        assertTrue("it must stop before all 6 rejected rounds: ${result.iterations}", result.iterations <= 5)
    }
}
