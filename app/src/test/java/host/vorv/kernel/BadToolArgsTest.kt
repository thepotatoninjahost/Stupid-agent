package host.vorv.kernel

import com.google.gson.JsonObject
import host.vorv.data.entity.ToolCall
import host.vorv.llm.Llm
import host.vorv.tools.Tool
import host.vorv.tools.ToolContext
import host.vorv.tools.ToolResult
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 0.9.54: a provider that keeps sending unparseable tool arguments must stop with a message, not crash. */
class BadToolArgsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class ScriptedLlm(private val script: List<Llm.LlmResponse>) : Llm {
        override val label = "scripted"
        private var i = 0
        override suspend fun step(messages: List<Llm.Message>, tools: List<Llm.ToolSpec>): Llm.LlmResponse =
            script[i++]
    }

    private class Sink : KernelEventSink {
        override suspend fun logEpisode(kind: String, summary: String, detailsJson: String) {}
        override suspend fun insertToolCall(call: ToolCall) {}
        override suspend fun recordSkillResult(toolName: String, ok: Boolean) {}
        override suspend fun setTaskIterations(taskId: String, iterations: Int) {}
    }

    private class LooseTool : Tool {
        override val name = "js_exec"
        override val description = "fake"
        override val maxCallsPerTask = 20
        override fun schema() = JsonObject().apply { addProperty("type", "object") }
        override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult =
            ToolResult(true, "ran", 1)
    }

    @Test
    fun `repeated unparseable tool arguments stop cleanly`() = runTest {
        val bad = Llm.LlmResponse.ToolUse(
            toolCalls = listOf(Llm.ToolCall(id = "call-1", name = "js_exec", arguments = "{\"code\":")),
            reasoning = null,
        )
        val llm = ScriptedLlm(List(8) { bad })
        val result = CognitiveKernel(Sink(), listOf(LooseTool()), tmp.newFolder("badargs"))
            .run("t-badargs", "MODE check bad_tool_arguments?", llm, null)

        assertFalse("must not report success", result.ok)
        assertTrue(
            "must explain the malformed arguments/stuck loop: ${result.answer}",
            result.answer.contains("could not run") || result.answer.contains("stopped"),
        )
    }
}
