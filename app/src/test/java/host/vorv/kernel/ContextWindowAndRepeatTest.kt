package host.vorv.kernel

import com.google.gson.JsonObject
import host.vorv.data.entity.ToolCall
import host.vorv.llm.ContextLimit
import host.vorv.llm.ContextWindowExceededException
import host.vorv.llm.Llm
import host.vorv.tools.Tool
import host.vorv.tools.ToolContext
import host.vorv.tools.ToolResult
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The two field failures of 0.9.90, in the kernel.
 *
 * 1. "The model cannot fit this request on iteration 1: the prompt budget was
 *    100000 tokens with 27 tools rendered." The provider had said how big its
 *    window is; the app had a flat number of its own and ignored it. Now the
 *    task shrinks the conversation to the provider's own figure and asks
 *    again.
 *
 * 2. "I stopped because I called 'file_read' with the same input 5 times in a
 *    row." That was a dead end: the model was never told it was looping. Now
 *    it gets ONE correction, plainly, and the task carries on if it changes
 *    its mind.
 */
class ContextWindowAndRepeatTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class Sink : KernelEventSink {
        val episodes = mutableListOf<Triple<String, String, String>>()
        override suspend fun logEpisode(kind: String, summary: String, detailsJson: String) {
            yield()
            episodes.add(Triple(kind, summary, detailsJson))
        }
        override suspend fun insertToolCall(call: ToolCall) {}
        override suspend fun recordSkillResult(toolName: String, ok: Boolean) {}
        override suspend fun setTaskIterations(taskId: String, iterations: Int) {}
    }

    private class StepTool(override val maxCallsPerTask: Int = 100) : Tool {
        override val name = "step"
        override val description = "one step"
        override fun schema() = JsonObject().apply { addProperty("type", "object") }
        override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult =
            ToolResult(true, "stepped", 1)
    }

    private fun kernel(sink: Sink, tools: List<Tool>) =
        CognitiveKernel(sink, tools, tmp.newFolder("out"))

    /**
     * A provider that refuses the first request as too long — naming its
     * window, the way vLLM does — and answers the next one.
     */
    private class RefusingLlm(
        private val window: Int,
        private val requested: Int,
    ) : Llm {
        override val label = "refusing"
        var calls = 0
        val seen = mutableListOf<List<Llm.Message>>()

        override suspend fun step(
            messages: List<Llm.Message>,
            tools: List<Llm.ToolSpec>,
        ): Llm.LlmResponse {
            calls++
            seen += messages
            if (calls == 1) {
                val body = "This model's maximum context length is $window tokens. However, you " +
                    "requested $requested tokens (40000 in the messages, 260000 in the completion). " +
                    "Please reduce the length of the messages."
                throw ContextWindowExceededException(400, body, ContextLimit(window, requested))
            }
            return Llm.LlmResponse.Text("finished after the request was shortened", done = true)
        }
    }

    @Test
    fun `a refusal that names the window is answered with a shorter request`() = runTest {
        val sink = Sink()
        val llm = RefusingLlm(window = 20_000, requested = 30_000)

        val result = kernel(sink, emptyList()).run("t-ctx", "do the job", llm, null)

        assertTrue("the task must carry on: ${result.answer}", result.ok)
        assertEquals("the request must be sent again", 2, llm.calls)
        assertTrue(
            "the shortening must be recorded: ${sink.episodes.map { it.first }}",
            sink.episodes.any { it.first == "context_shrunk" },
        )
    }

    @Test
    fun `the provider's own numbers are used, not a guess`() = runTest {
        val sink = Sink()
        val llm = RefusingLlm(window = 20_000, requested = 30_000)

        kernel(sink, emptyList()).run("t-ctx2", "do the job", llm, null)

        val note = sink.episodes.first { it.first == "context_shrunk" }
        assertTrue("the window must be named: ${note.second}", note.second.contains("20000"))
        assertTrue("the request size must be named: ${note.second}", note.second.contains("30000"))
    }

    @Test
    fun `a model that repeats itself is corrected once and the task carries on`() = runTest {
        val sink = Sink()
        val same = Llm.LlmResponse.ToolUse(
            toolCalls = listOf(Llm.ToolCall("same", "step", """{"x":"same"}""")),
            reasoning = "again",
        )
        val different = Llm.LlmResponse.ToolUse(
            toolCalls = listOf(Llm.ToolCall("other", "step", """{"x":"different"}""")),
            reasoning = "changed my mind",
        )
        val llm = object : Llm {
            override val label = "scripted"
            var calls = 0
            override suspend fun step(
                messages: List<Llm.Message>,
                tools: List<Llm.ToolSpec>,
            ): Llm.LlmResponse {
                calls++
                return when (calls) {
                    in 1..5 -> same
                    6 -> different
                    else -> Llm.LlmResponse.Text("finished", done = true)
                }
            }
        }

        val result = kernel(sink, listOf(StepTool())).run("t-correct", "do the job", llm, null)

        assertTrue("the task must carry on after the correction: ${result.answer}", result.ok)
        assertEquals(
            "the correction must be recorded: ${sink.episodes.map { it.first }}",
            true,
            sink.episodes.any { it.first == "repeat_corrective" },
        )
        // Four identical calls ran, the fifth was refused, the sixth was a
        // different call: five tool calls in all.
        assertEquals("only the repeated call must be refused", 5, result.toolCalls)
    }

    @Test
    fun `the correction is given as a plain message to the model`() = runTest {
        val sink = Sink()
        val same = Llm.LlmResponse.ToolUse(
            toolCalls = listOf(Llm.ToolCall("same", "step", """{"x":"same"}""")),
            reasoning = "again",
        )
        var seenMessages: List<Llm.Message> = emptyList()
        val llm = object : Llm {
            override val label = "scripted"
            var calls = 0
            override suspend fun step(
                messages: List<Llm.Message>,
                tools: List<Llm.ToolSpec>,
            ): Llm.LlmResponse {
                calls++
                if (calls >= 6) seenMessages = messages
                return if (calls <= 5) same else Llm.LlmResponse.Text("finished", done = true)
            }
        }

        kernel(sink, listOf(StepTool())).run("t-correct2", "do the job", llm, null)

        val correction = seenMessages.firstOrNull { it.role == "user" && it.content.contains("CORRECTION") }
        assertTrue("the model must be told what it did: ${seenMessages.map { it.role }}", correction != null)
        assertTrue(correction!!.content.contains("step"))
        // The refused tool call must still be answered, or a provider refuses
        // a request whose assistant message has a tool call with no result.
        assertTrue(
            "the refused call must be answered: ${seenMessages.map { it.role }}",
            seenMessages.any { it.role == "tool" && it.content.contains("was not executed") },
        )
    }
}
