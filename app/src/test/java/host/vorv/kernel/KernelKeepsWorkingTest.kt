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
 * The kernel must keep pushing a text-only model to act until the job is done
 * or the model plainly says it cannot continue. A first text reply is not a
 * finished result, and the nudge must name the real job instead of a canned
 * package-manager example.
 */
class KernelKeepsWorkingTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class ScriptedLlm(private val script: List<Llm.LlmResponse>) : Llm {
        override val label = "scripted"
        val steps = mutableListOf<List<Llm.Message>>()
        private var i = 0
        override suspend fun step(messages: List<Llm.Message>, tools: List<Llm.ToolSpec>): Llm.LlmResponse {
            steps.add(messages.toList())
            return script[i++]
        }
    }

    private class WriteTool(private val onRun: () -> Unit = {}) : Tool {
        override val name = "file_write"
        override val description = "Write a text file."
        override fun schema() = JsonObject().apply {
            addProperty("type", "object")
            add("properties", JsonObject().apply {
                add("x", JsonObject().apply { addProperty("type", "string") })
            })
            add("required", com.google.gson.JsonArray().apply { add("x") })
        }
        override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult {
            onRun()
            return ToolResult(true, "wrote out.txt", 1)
        }
    }

    private class Sink : KernelEventSink {
        val episodes = mutableListOf<Triple<String, String, String>>()
        val toolCalls = mutableListOf<ToolCall>()
        override suspend fun logEpisode(kind: String, summary: String, detailsJson: String) {
            episodes.add(Triple(kind, summary, detailsJson))
        }
        override suspend fun insertToolCall(call: ToolCall) { toolCalls.add(call) }
        override suspend fun recordSkillResult(toolName: String, ok: Boolean) {}
        override suspend fun setTaskIterations(taskId: String, iterations: Int) {}
    }

    private fun toolUse(name: String, argsJson: String) = Llm.LlmResponse.ToolUse(
        toolCalls = listOf(Llm.ToolCall(id = "call-1", name = name, arguments = argsJson)),
        reasoning = "need $name",
    )

    private fun kernel(sink: Sink, tools: List<Tool>) =
        CognitiveKernel(sink, tools, tmp.newFolder("outputs"))

    @Test
    fun `early text answers are pushed back more than once until the tool runs and the job finishes`() = runTest {
        val sink = Sink()
        var runs = 0
        val llm = ScriptedLlm(listOf(
            Llm.LlmResponse.Text("I will create notes.txt for you now.", done = true),
            Llm.LlmResponse.Text("Here is how you can create notes.txt: open an editor and save it.", done = true),
            toolUse("file_write", """{"x":"notes.txt"}"""),
            Llm.LlmResponse.Text("Created notes.txt. [cite:file:notes.txt]", done = true),
        ))

        val result = kernel(sink, listOf(WriteTool { runs++ }))
            .run("job-keep", "Create notes.txt in the workspace with the project notes", llm, null)

        assertTrue("the job must finish after the tool runs: ${result.answer}", result.ok)
        assertEquals("the tool must actually run", 1, result.toolCalls)
        assertEquals(1, runs)
        assertEquals("the final answer is the one after the tool ran", 4, llm.steps.size)

        val nudges = sink.episodes.filter { it.first == "nudge" }
        assertTrue("the model must be pushed back more than once, got ${nudges.size}", nudges.size >= 2)

        val firstNudge = llm.steps[1].last { it.role == "user" }.content
        assertTrue("the nudge must name the real job: $firstNudge", firstNudge.contains("Create notes.txt"))
        assertFalse(
            "the nudge must not hard-code an apt-get example: $firstNudge",
            firstNudge.contains("apt-get install -y git"),
        )
        assertTrue("the finished answer is returned: ${result.answer}", result.answer.contains("Created notes.txt"))
    }

    @Test
    fun `a model that plainly says it cannot continue stops honestly without more nudges`() = runTest {
        val sink = Sink()
        val llm = ScriptedLlm(listOf(
            Llm.LlmResponse.Text(
                "I cannot continue: the package manager is not reachable from this device.",
                done = true,
            ),
        ))

        val result = kernel(sink, listOf(WriteTool()))
            .run("job-cannot", "Install git in the workspace", llm, null)

        assertFalse("the job was not done", result.ok)
        assertEquals("model_cannot_continue", result.error)
        assertEquals("no nudge is needed when the model plainly cannot continue", 1, llm.steps.size)
        assertTrue("the model's plain reason is kept: ${result.answer}", result.answer.contains("cannot continue"))
    }

    @Test
    fun `after the nudges run out a text-only non-answer is not delivered as a finished result`() = runTest {
        val sink = Sink()
        val llm = ScriptedLlm(List(4) { i ->
            Llm.LlmResponse.Text("Step ${i + 1}: here is an essay about how you could do the job.", done = true)
        })

        val result = kernel(sink, listOf(WriteTool()))
            .run("job-text", "Build the notes file", llm, null)

        assertFalse("text alone must not count as a finished job", result.ok)
        assertEquals("not_done", result.error)
        assertEquals(0, result.toolCalls)
        assertTrue(
            "the kernel must nudge more than once before it stops",
            sink.episodes.count { it.first == "nudge" } >= 2,
        )
        assertTrue("the stop must name the real job: ${result.answer}", result.answer.contains("Build the notes file"))
        assertTrue("the stop must explain the work is not done: ${result.answer}", result.answer.contains("not done"))
    }
}
