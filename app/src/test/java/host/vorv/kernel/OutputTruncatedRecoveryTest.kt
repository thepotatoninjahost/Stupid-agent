package host.vorv.kernel

import com.google.gson.JsonObject
import host.vorv.data.entity.ToolCall
import host.vorv.llm.Llm
import host.vorv.llm.OutputTruncatedException
import host.vorv.tools.Tool
import host.vorv.tools.ToolContext
import host.vorv.tools.ToolResult
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * A reply that hits the output ceiling before writing anything is a token
 * limit, not a dead provider. The kernel must tell the model to split the work
 * and continue, and only stop after repeated truncated replies.
 */
class OutputTruncatedRecoveryTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class TruncatingLlm(private val failures: Int) : Llm {
        override val label = "truncating"
        var steps = 0
        val seen = mutableListOf<List<Llm.Message>>()
        override suspend fun step(messages: List<Llm.Message>, tools: List<Llm.ToolSpec>): Llm.LlmResponse {
            steps++
            seen += messages.toList()
            if (steps <= failures) {
                throw OutputTruncatedException(
                    "HTTP 200, but model \"nvidia/nemotron-3-ultra-550b-a55b\" hit the 8192-token output ceiling before saying anything.",
                )
            }
            return Llm.LlmResponse.Text("Here is the greeting.", done = true)
        }
    }

    private class QuietSink : KernelEventSink {
        override suspend fun logEpisode(kind: String, summary: String, detailsJson: String) = Unit
        override suspend fun insertToolCall(call: ToolCall) = Unit
        override suspend fun recordSkillResult(toolName: String, ok: Boolean) = Unit
        override suspend fun setTaskIterations(taskId: String, iterations: Int) = Unit
    }

    private class NoopTool : Tool {
        override val name = "noop"
        override val description = "noop"
        override fun schema() = JsonObject().apply { addProperty("type", "object") }
        override suspend fun run(input: JsonObject, ctx: ToolContext) =
            ToolResult(true, "ok", 1)
    }

    @Test
    fun `an empty truncated reply is retried with a split-work correction`() = runTest {
        val llm = TruncatingLlm(failures = 1)
        val result = CognitiveKernel(QuietSink(), listOf(NoopTool()), tmp.newFolder("recover"))
            .run("t-truncation", "Say hello.", llm, null)

        assertTrue("the task must recover after one truncated reply: ${result.answer}", result.ok)
        assertEquals("the model must be called again after the empty truncated reply", 2, llm.steps)
        val correction = llm.seen.last().lastOrNull()?.content.orEmpty()
        assertTrue(
            "the retry must carry a split-work correction: $correction",
            correction.contains("output ceiling", ignoreCase = true) &&
                correction.contains("split", ignoreCase = true),
        )
    }

    @Test
    fun `repeated empty truncated replies stop honestly instead of spinning`() = runTest {
        val llm = TruncatingLlm(failures = 20)
        val result = CognitiveKernel(QuietSink(), listOf(NoopTool()), tmp.newFolder("cap"))
            .run("t-truncation-cap", "Say hello.", llm, null)

        assertFalse("the task must not report success: ${result.answer}", result.ok)
        assertTrue("the cap must stop the loop: ${result.answer}", llm.steps <= 4)
        assertTrue(
            "the answer must name the output ceiling: ${result.answer}",
            result.answer.contains("output ceiling", ignoreCase = true),
        )
    }
}
