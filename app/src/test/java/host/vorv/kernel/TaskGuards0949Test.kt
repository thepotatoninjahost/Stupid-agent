package host.vorv.kernel

import com.google.gson.JsonObject
import host.vorv.data.entity.ToolCall
import host.vorv.llm.Llm
import host.vorv.tools.Tool
import host.vorv.tools.ToolContext
import host.vorv.tools.ToolResult
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 0.9.49 malformed-JSON guard; 0.9.50 removes the call cap (owner rule). */
class TaskGuards0949Test {

    @get:Rule
    val tmp = TemporaryFolder()

    private class Sink : KernelEventSink {
        override suspend fun logEpisode(kind: String, summary: String, detailsJson: String) {}
        override suspend fun insertToolCall(call: ToolCall) {}
        override suspend fun recordSkillResult(toolName: String, ok: Boolean) {}
        override suspend fun setTaskIterations(taskId: String, iterations: Int) {}
    }

    private class ScriptedLlm(private val script: List<Llm.LlmResponse>) : Llm {
        override val label = "scripted"
        val requests = mutableListOf<List<Llm.Message>>()
        private var i = 0
        override suspend fun step(messages: List<Llm.Message>, tools: List<Llm.ToolSpec>): Llm.LlmResponse {
            requests.add(messages.toList())
            return script[i++]
        }
    }

    private class LooseTool(private val runs: () -> Unit) : Tool {
        override val name = "loose"
        override val description = "No required arguments."
        override val maxCallsPerTask = 1000
        override fun schema() = JsonObject().apply {
            addProperty("type", "object")
            add("properties", JsonObject())
        }
        override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult {
            runs()
            return ToolResult(true, "ran", 1)
        }
    }

    private class StepTool(private val runs: () -> Unit) : Tool {
        override val name = "step"
        override val description = "One step."
        override val maxCallsPerTask = 1000
        override fun schema() = JsonObject().apply {
            addProperty("type", "object")
            add("properties", JsonObject().apply {
                add("x", JsonObject().apply { addProperty("type", "string") })
            })
            add("required", com.google.gson.JsonArray().apply { add("x") })
        }
        override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult {
            runs()
            return ToolResult(true, "stepped", 1)
        }
    }

    private fun toolUse(calls: List<Llm.ToolCall>) =
        Llm.LlmResponse.ToolUse(calls, reasoning = "calling tools")

    @Test
    fun `malformed json arguments are rejected instead of running a loose tool`() = runTest {
        var runs = 0
        val llm = ScriptedLlm(listOf(
            toolUse(listOf(Llm.ToolCall("c1", "loose", "{not valid json"))),
            Llm.LlmResponse.Text("fixed", done = true),
        ))
        val kernel = CognitiveKernel(Sink(), listOf(LooseTool { runs++ }), tmp.newFolder("out"))

        kernel.run("t-bad-json", "check the tool boundary", llm, null)

        assertEquals("a malformed call must never dispatch the tool", 0, runs)
        val toolMessages = llm.requests[1].filter { it.role == "tool" }
        assertTrue("the model must be told its arguments were invalid", toolMessages.isNotEmpty())
        assertTrue(
            "the correction must name the JSON problem: ${toolMessages.first().content}",
            toolMessages.first().content.contains("JSON", ignoreCase = true),
        )
    }

    @Test
    fun `one response runs every requested tool call without refusing any`() = runTest {
        var runs = 0
        val calls = (0 until 105).map { i ->
            Llm.ToolCall("c$i", "step", """{"x":"$i"}""")
        }
        val llm = ScriptedLlm(listOf(
            toolUse(calls),
            Llm.LlmResponse.Text("done", done = true),
        ))
        val kernel = CognitiveKernel(Sink(), listOf(StepTool { runs++ }), tmp.newFolder("out"))

        val result = kernel.run("t-large-reply", "do the large reply work", llm, null)

        assertTrue(result.ok)
        assertEquals("every requested call must run; none may be dropped", 105, runs)
        assertEquals("the app must report all 105 tool calls it ran", 105, result.toolCalls)
        val toolMessages = llm.requests[1].filter { it.role == "tool" }
        assertEquals("every call needs its paired tool message", 105, toolMessages.size)
        assertTrue(
            "each tool result must be the real result, not a cap refusal:",
            toolMessages.all { it.content.contains("stepped") },
        )
        assertTrue(
            "no call may be refused with a tool-call cap sentence",
            toolMessages.none { it.content.contains("more than 100", ignoreCase = true) },
        )
    }
}
