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
 * The field failure: "delete the wifi scanner" ran 43 rounds, called the same
 * tools over and over, and died with "I kept calling tools whose budget for
 * this task was already used up (3 calls in a row)". Nothing was executed for
 * those calls, and the tool that had run out of budget was STILL OFFERED to
 * the model every round.
 *
 * These tests cover the fix: an exhausted tool is WITHDRAWN from the roster
 * the model is offered, the model is told, and it can finish the job with the
 * tools that are left. They also cover the safeguard that stays: a model that
 * keeps calling a tool it was TOLD is gone is still stopped and asked.
 */
class ExhaustedToolWithdrawalTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** Records the tool roster the model was offered on every call. */
    private class RecordingLlm(private val script: List<Llm.LlmResponse>) : Llm {
        override val label = "fake"
        val rosters = mutableListOf<List<String>>()
        val histories = mutableListOf<List<Llm.Message>>()
        private var i = 0
        override suspend fun step(messages: List<Llm.Message>, tools: List<Llm.ToolSpec>): Llm.LlmResponse {
            rosters.add(tools.map { it.name })
            histories.add(messages.toList())
            return script[i++]
        }
    }

    private class FakeTool(
        override val name: String,
        override val maxCallsPerTask: Int = 20,
        private val onRun: () -> Unit = {},
    ) : Tool {
        override val description = "fake $name"
        override fun schema() = JsonObject().apply {
            addProperty("type", "object")
            add("properties", JsonObject().apply {
                add("x", JsonObject().apply { addProperty("type", "string") })
            })
            add("required", com.google.gson.JsonArray().apply { add("x") })
        }
        override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult {
            onRun()
            return ToolResult(true, "did $name", 1)
        }
    }

    private class FakeSink : KernelEventSink {
        val episodes = mutableListOf<Triple<String, String, String>>()
        val toolCalls = mutableListOf<ToolCall>()
        override suspend fun logEpisode(kind: String, summary: String, detailsJson: String) {
            episodes.add(Triple(kind, summary, detailsJson))
        }
        override suspend fun insertToolCall(call: ToolCall) { toolCalls.add(call) }
        override suspend fun recordSkillResult(toolName: String, ok: Boolean) {}
        override suspend fun setTaskIterations(taskId: String, iterations: Int) {}
    }

    /**
     * A tool call. The argument differs per call so the kernel's own
     * "same call 5 times in a row" guard does not fire before the guard under
     * test: the two guards are separate claims.
     */
    private fun toolUse(name: String, n: Int = 0): Llm.LlmResponse.ToolUse =
        Llm.LlmResponse.ToolUse(
            toolCalls = listOf(
                Llm.ToolCall(id = "call-$n", name = name, arguments = """{"x":"v$n"}""")),
            reasoning = "need $name",
        )

    /**
     * The claim: when a tool's per-task budget is gone, it is NOT offered to
     * the model again. The old code kept it in the roster, so the model kept
     * being invited to call a tool that could not run.
     */
    @Test
    fun `an exhausted tool is withdrawn from the roster the model is offered`() = runTest {
        val sink = FakeSink()
        val llm = RecordingLlm(listOf(
            toolUse("reader"),
            toolUse("reader"),   // second call: the budget is spent
            toolUse("other"),
            Llm.LlmResponse.Text("done", done = true),
        ))
        val reader = FakeTool("reader", maxCallsPerTask = 1)
        val other = FakeTool("other")

        CognitiveKernel(sink, listOf(reader, other), tmp.newFolder("out"))
            .run("t1", "delete the wifi scanner", llm, null)

        assertTrue("the tool must be offered first: ${llm.rosters}", "reader" in llm.rosters[0])
        val afterExhaustion = llm.rosters[2]
        assertFalse(
            "the exhausted tool must NOT be offered again: $afterExhaustion",
            "reader" in afterExhaustion,
        )
        assertTrue("the other tool must still be there: $afterExhaustion", "other" in afterExhaustion)
    }

    /**
     * The claim: the first exhausted call does NOT kill the task. The model is
     * told the tool is gone and can finish with another tool. The old code
     * stopped the task with "3 calls in a row" after three rate-limited calls.
     */
    @Test
    fun `the first exhausted call does not stop the task and the model can finish`() = runTest {
        val sink = FakeSink()
        val llm = RecordingLlm(listOf(
            toolUse("reader"),
            toolUse("reader"),   // rate limited: budget spent
            toolUse("other"),
            Llm.LlmResponse.Text("Deleted it.", done = true),
        ))
        var otherRuns = 0
        val reader = FakeTool("reader", maxCallsPerTask = 1)
        val other = FakeTool("other", onRun = { otherRuns++ })

        val result = CognitiveKernel(sink, listOf(reader, other), tmp.newFolder("out"))
            .run("t1", "delete the wifi scanner", llm, null)

        assertTrue("the task must finish: ${result.answer}", result.ok)
        assertEquals("the other tool must really run", 1, otherRuns)
        assertFalse("it must not be the old stuck error", result.error == "stuck_exhausted")
    }

    /** The model is told plainly, in its own history, that the tool is gone. */
    @Test
    fun `the model is told that the exhausted tool was removed`() = runTest {
        val sink = FakeSink()
        val llm = RecordingLlm(listOf(
            toolUse("reader"),
            toolUse("reader"),
            Llm.LlmResponse.Text("done", done = true),
        ))
        val reader = FakeTool("reader", maxCallsPerTask = 1)

        CognitiveKernel(sink, listOf(reader), tmp.newFolder("out"))
            .run("t1", "q", llm, null)

        val told = llm.histories[2].any { m ->
            m.role == "user" && m.content.contains("reader") &&
                m.content.contains("removed from the tools you can call")
        }
        assertTrue("the model must be told in plain words: ${llm.histories[2]}", told)
    }

    /**
     * The safeguard that stays: a model that keeps calling a tool it was TOLD
     * is gone is stuck, and the owner is asked rather than left with a spinner.
     */
    @Test
    fun `calling a withdrawn tool three times in a row stops and asks the owner`() = runTest {
        val sink = FakeSink()
        val llm = RecordingLlm(
            List(6) { i -> toolUse("reader", i) } + listOf(Llm.LlmResponse.Text("x", done = true)))
        val reader = FakeTool("reader", maxCallsPerTask = 1)

        val result = CognitiveKernel(sink, listOf(reader), tmp.newFolder("out"))
            .run("t1", "q", llm, null)

        assertFalse("a stuck task must not claim success", result.ok)
        assertEquals("stuck_exhausted", result.error)
        assertTrue("it must ask the owner: ${result.answer}", result.answer.contains("Do you want me to continue"))
        assertTrue("it must name the tool: ${result.answer}", result.answer.contains("reader"))
    }

    /**
     * Several calls in ONE reply all arrive before the model could have seen
     * the note, so they must not be counted as the model ignoring it.
     */
    @Test
    fun `several exhausted calls in one reply are not counted as repeated known calls`() = runTest {
        val sink = FakeSink()
        val llm = RecordingLlm(listOf(
            Llm.LlmResponse.ToolUse(
                toolCalls = listOf(
                    Llm.ToolCall("c1", "reader", """{"x":"1"}"""),
                    Llm.ToolCall("c2", "reader", """{"x":"2"}"""),
                    Llm.ToolCall("c3", "reader", """{"x":"3"}"""),
                ),
                reasoning = "three at once",
            ),
            toolUse("other"),
            Llm.LlmResponse.Text("done", done = true),
        ))
        val reader = FakeTool("reader", maxCallsPerTask = 1)
        val other = FakeTool("other")

        val result = CognitiveKernel(sink, listOf(reader, other), tmp.newFolder("out"))
            .run("t1", "q", llm, null)

        assertTrue("the task must not be killed by one reply: ${result.answer}", result.ok)
        assertFalse("it must not be the stuck error", result.error == "stuck_exhausted")
    }
}
