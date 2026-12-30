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
 * 0.9.91: the kernel's own behaviour when a model loops.
 *
 * Three claims:
 *
 *  1. a model that goes ROUND IN CIRCLES is corrected once and then stopped,
 *     and the owner is told what actually happened ("circles", not "the same
 *     call five times in a row");
 *  2. EVERY tool call of the corrected reply is answered — a provider refuses
 *     a request whose assistant message carries tool calls without their tool
 *     results;
 *  3. the notes for the model come AFTER every tool result of the reply, never
 *     between two of them: the assistant message's tool calls must be
 *     answered, one tool message each, before the next user turn.
 */
class KernelLoopAndOrder091Test {

    @get:Rule
    val tmp = TemporaryFolder()

    private class Sink : KernelEventSink {
        val episodes = mutableListOf<Triple<String, String, String>>()
        override suspend fun logEpisode(kind: String, summary: String, detailsJson: String) {
            episodes.add(Triple(kind, summary, detailsJson))
        }
        override suspend fun insertToolCall(call: ToolCall) {}
        override suspend fun recordSkillResult(toolName: String, ok: Boolean) {}
        override suspend fun setTaskIterations(taskId: String, iterations: Int) {}
    }

    /** Records every request the model was asked with. */
    private class RecordingLlm(private val script: List<Llm.LlmResponse>) : Llm {
        override val label = "scripted"
        val histories = mutableListOf<List<Llm.Message>>()
        private var i = 0
        override suspend fun step(
            messages: List<Llm.Message>,
            tools: List<Llm.ToolSpec>,
        ): Llm.LlmResponse {
            histories.add(messages.toList())
            return script[i++]
        }
    }

    private class StepTool(
        override val name: String = "step",
        override val maxCallsPerTask: Int = 100,
    ) : Tool {
        override val description = "one step"
        override fun schema() = JsonObject().apply { addProperty("type", "object") }
        override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult =
            ToolResult(true, "stepped", 1)
    }

    /**
     * Claim 1: a model that goes round in circles is stopped, and the owner is
     * told it was CIRCLING.
     *
     * The old breaker compared a call with the one before it, so an
     * alternating model was never caught at all: it ran until the iteration
     * cap, doing nothing, and the task ended with a spinner.
     */
    @Test
    fun `a model that goes round in circles is corrected once and then stopped`() = runTest {
        val sink = Sink()
        val script = (1..20).map { i ->
            Llm.LlmResponse.ToolUse(
                toolCalls = listOf(
                    Llm.ToolCall("call-$i", "step", """{"x":"${if (i % 2 == 1) "A" else "B"}"}"""),
                ),
                reasoning = "again",
            )
        } + Llm.LlmResponse.Text("never reached", done = true)
        val llm = RecordingLlm(script)

        val result = CognitiveKernel(sink, listOf(StepTool()), tmp.newFolder("out"))
            .run("t-cycle", "do the job", llm, null)

        assertFalse("a stuck task must not claim success: ${result.answer}", result.ok)
        assertEquals("the task must stop on the breaker", "stuck_repeating", result.error)
        assertTrue(
            "the owner must be asked: ${result.answer}",
            result.answer.contains("Do you want me to continue"),
        )
        assertTrue(
            "the owner must be told it was CIRCLING, not that one call repeated: ${result.answer}",
            result.answer.contains("circles"),
        )
        assertEquals(
            "the model must be corrected exactly once: ${sink.episodes.map { it.first }}",
            1,
            sink.episodes.count { it.first == "repeat_corrective" },
        )
        assertTrue(
            "it must stop far short of the scripted rounds: ${result.iterations}",
            result.iterations <= 12,
        )
    }

    /**
     * Claim 2: EVERY tool call of the corrected reply is answered.
     *
     * The old code broke out of the loop at the first refused call, so the
     * remaining calls of the SAME assistant message were left unanswered — and
     * a provider refuses a request whose assistant message carries tool calls
     * without their tool results.
     */
    @Test
    fun `every tool call of the corrected reply is answered`() = runTest {
        val sink = Sink()
        // Five identical calls in a row reach the breaker. The FIFTH reply
        // carries THREE calls, so the two after the refused one would be left
        // unanswered by the old code.
        val same = Llm.LlmResponse.ToolUse(
            toolCalls = listOf(Llm.ToolCall("same", "step", """{"x":"same"}""")),
            reasoning = "again",
        )
        val three = Llm.LlmResponse.ToolUse(
            toolCalls = listOf(
                Llm.ToolCall("c1", "step", """{"x":"same"}"""),
                Llm.ToolCall("c2", "step", """{"x":"same"}"""),
                Llm.ToolCall("c3", "step", """{"x":"same"}"""),
            ),
            reasoning = "three at once",
        )
        val llm = RecordingLlm(
            listOf(same, same, same, same, three) + Llm.LlmResponse.Text("done", done = true),
        )

        CognitiveKernel(sink, listOf(StepTool()), tmp.newFolder("out2"))
            .run("t-answer", "do the job", llm, null)

        // The request AFTER the correction carries the three calls and must
        // carry three tool results answering them.
        val after = llm.histories.last()
        // Only the results that answer the LAST assistant turn count: the
        // earlier turns' results are still in the history, and they were
        // answered properly.
        val lastAssistant = after.indexOfLast { it.role == "assistant" }
        val answered = after.drop(lastAssistant + 1).filter { it.role == "tool" }
        assertEquals(
            "every call of the corrected reply must be answered: ${after.map { it.role }}",
            3,
            answered.size,
        )
        assertEquals(
            "each answer must belong to its own call: ${answered.map { it.toolCallId }}",
            listOf("c1", "c2", "c3"),
            answered.map { it.toolCallId },
        )
    }

    /**
     * Claim 3: the NOTE comes after every tool result of the reply.
     *
     * A note placed BETWEEN two tool results breaks the order every
     * [OI]-compatible server expects: the assistant message's tool calls must
     * be answered, one tool message each, before the next user turn.
     */
    @Test
    fun `a note for the model comes after every tool result of the reply`() = runTest {
        val sink = Sink()
        // One reply: the FIRST call's budget is spent, the SECOND one runs.
        // The NOTE about the spent budget must not land between the two tool
        // results.
        val script = listOf(
            Llm.LlmResponse.ToolUse(
                toolCalls = listOf(
                    Llm.ToolCall("c1", "spent", """{"x":"1"}"""),
                    Llm.ToolCall("c2", "runner", """{"x":"2"}"""),
                ),
                reasoning = "two at once",
            ),
            Llm.LlmResponse.Text("done", done = true),
        )
        val llm = RecordingLlm(script)
        val runner = StepTool("runner")
        val spent = StepTool("spent", maxCallsPerTask = 0)

        CognitiveKernel(sink, listOf(runner, spent), tmp.newFolder("out3"))
            .run("t-order", "do the job", llm, null)

        val history = llm.histories.last()
        val roles = history.map { it.role }
        val noteAt = history.indexOfFirst { it.role == "user" && it.content.contains("NOTE:") }
        val toolAt = history.withIndex().filter { it.value.role == "tool" }.map { it.index }

        assertTrue("the note must really be there: $roles", noteAt >= 0)
        assertEquals("there must be two tool results: $roles", 2, toolAt.size)
        assertTrue(
            "the note must come AFTER every tool result: $roles",
            toolAt.all { it < noteAt },
        )
    }
}
