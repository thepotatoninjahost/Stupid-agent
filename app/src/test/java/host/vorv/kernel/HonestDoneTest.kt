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
 * Honest completion: a text reply after a failed tool call, or before an APK
 * exists, must not be delivered as a successful task.
 */
class HonestDoneTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class ScriptedLlm(private val script: List<Llm.LlmResponse>) : Llm {
        override val label = "scripted"
        var steps = 0
        private var i = 0
        override suspend fun step(messages: List<Llm.Message>, tools: List<Llm.ToolSpec>): Llm.LlmResponse {
            steps++
            return script[i++]
        }
    }

    private class QuietSink : KernelEventSink {
        override suspend fun logEpisode(kind: String, summary: String, detailsJson: String) = Unit
        override suspend fun insertToolCall(call: ToolCall) = Unit
        override suspend fun recordSkillResult(toolName: String, ok: Boolean) = Unit
        override suspend fun setTaskIterations(taskId: String, iterations: Int) = Unit
    }

    private class ResultTool(
        override val name: String,
        private val result: ToolResult,
    ) : Tool {
        override val description = "test $name"
        override val maxCallsPerTask = 20
        override fun schema() = JsonObject().apply { addProperty("type", "object") }
        override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult = result
    }

    private fun toolUse(name: String) = Llm.LlmResponse.ToolUse(
        toolCalls = listOf(Llm.ToolCall(id = "c-$name", name = name, arguments = "{}")),
        reasoning = "call $name",
    )

    @Test
    fun `a done claim after a failed tool is pushed back and never reported as success`() = runTest {
        val llm = ScriptedLlm(
            listOf(toolUse("build_app")) +
                List(8) { Llm.LlmResponse.Text("Done — the APK is built.", done = true) },
        )
        val failed = ResultTool(
            "build_app",
            ToolResult(false, "BUILD FAILED", 1, error = "compile error in Main.kt"),
        )
        val result = CognitiveKernel(QuietSink(), listOf(failed), tmp.newFolder("failed"))
            .run("t-failed", "Build a signed APK for the notes app", llm, null)

        assertFalse("a failed build must not be reported as done: ${result.answer}", result.ok)
        assertTrue("the kernel must push back after the failed tool", llm.steps >= 3)
    }

    @Test
    fun `an apk request is not done until build_app has succeeded`() = runTest {
        val llm = ScriptedLlm(
            listOf(toolUse("file_write")) +
                List(8) { Llm.LlmResponse.Text("Done — the app is built.", done = true) },
        )
        val wrote = ResultTool("file_write", ToolResult(true, "Wrote 10 chars to Main.kt", 1))
        val result = CognitiveKernel(QuietSink(), listOf(wrote), tmp.newFolder("noapk"))
            .run("t-noapk", "Build a signed APK for the notes app", llm, null)

        assertFalse("an APK task with no successful build_app is not done: ${result.answer}", result.ok)
        assertTrue("the kernel must push the model to build and prove the APK", llm.steps >= 3)
    }

    @Test
    fun `an apk request succeeds after build_app proves the APK exists`() = runTest {
        val llm = ScriptedLlm(
            listOf(
                toolUse("build_app"),
                Llm.LlmResponse.Text("Done — the APK is built.", done = true),
            ),
        )
        val built = ResultTool(
            "build_app",
            ToolResult(true, "BUILD OK\nkotlinc: ok\napk: /tmp/app.apk (100 bytes)", 1),
        )
        val result = CognitiveKernel(QuietSink(), listOf(built), tmp.newFolder("built"))
            .run("t-built", "Build a signed APK for the notes app", llm, null)

        assertTrue("a proven build is done: ${result.answer}", result.ok)
        assertEquals(1, result.toolCalls)
    }

    @Test
    fun `a truncated answer to an action request is continued instead of reported done`() = runTest {
        val llm = ScriptedLlm(
            listOf(
                toolUse("file_write"),
                Llm.LlmResponse.Text("I started writing the long file but ran out", done = false),
                Llm.LlmResponse.Text("Finished the notes file. [cite:file:notes.txt]", done = true),
            ),
        )
        val wrote = ResultTool("file_write", ToolResult(true, "Wrote 10 chars to notes.txt", 1))
        val result = CognitiveKernel(QuietSink(), listOf(wrote), tmp.newFolder("truncated"))
            .run("t-trunc", "Create notes.txt in the workspace with the project notes", llm, null)

        assertTrue("the continued answer must be accepted: ${result.answer}", result.ok)
        assertEquals("the kernel must nudge once and continue", 3, llm.steps)
        assertFalse(
            "the final answer is not the truncated one: ${result.answer}",
            result.answer.contains("ran out"),
        )
    }
}

