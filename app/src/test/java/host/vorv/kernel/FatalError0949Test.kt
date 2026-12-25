package host.vorv.kernel

import host.vorv.data.entity.ToolCall
import host.vorv.llm.Llm
import host.vorv.llm.LlmHttpException
import host.vorv.llm.provider.AllProvidersRestingException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 0.9.49: a refused key or a closed pool is not retried three times. */
class FatalError0949Test {

    @get:Rule
    val tmp = TemporaryFolder()

    private class Sink : KernelEventSink {
        val episodes = mutableListOf<String>()
        override suspend fun logEpisode(kind: String, summary: String, detailsJson: String) {
            episodes.add(kind)
        }
        override suspend fun insertToolCall(call: ToolCall) {}
        override suspend fun recordSkillResult(toolName: String, ok: Boolean) {}
        override suspend fun setTaskIterations(taskId: String, iterations: Int) {}
    }

    private class FailingLlm(private val error: Throwable) : Llm {
        override val label = "failing-provider"
        var calls = 0
        override suspend fun step(messages: List<Llm.Message>, tools: List<Llm.ToolSpec>): Llm.LlmResponse {
            calls++
            throw error
        }
    }

    @Test
    fun `a refused key fails once with a plain explanation`() = runTest {
        val sink = Sink()
        val llm = FailingLlm(LlmHttpException(401, "Unauthorized"))
        val kernel = CognitiveKernel(sink, emptyList(), tmp.newFolder("out"))

        val result = kernel.run("t-401", "do the job", llm, null)

        assertFalse(result.ok)
        assertEquals("a refused key must not be retried", 1, llm.calls)
        assertTrue(
            "the owner must be told the key was refused: ${result.answer}",
            result.answer.contains("refused the key", ignoreCase = true),
        )
    }

    @Test
    fun `a resting provider pool fails once instead of knocking again`() = runTest {
        val sink = Sink()
        val llm = FailingLlm(AllProvidersRestingException("Every free door is resting right now: NVIDIA · model until 14:30."))
        val kernel = CognitiveKernel(sink, emptyList(), tmp.newFolder("out"))

        val result = kernel.run("t-resting", "do the job", llm, null)

        assertFalse(result.ok)
        assertEquals("a resting pool must not be retried", 1, llm.calls)
        assertTrue(
            "the answer must repeat the pool sentence: ${result.answer}",
            result.answer.contains("Every free door is resting"),
        )
    }
}
