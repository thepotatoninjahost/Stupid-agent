package host.vorv.kernel

import com.google.gson.JsonObject
import host.vorv.data.entity.ToolCall
import host.vorv.llm.Llm
import host.vorv.tools.Tool
import host.vorv.tools.ToolContext
import host.vorv.tools.ToolResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The owner's rule: "If i accept a plan then it should be able to take as many
 * rounds as it needs." These tests pin the removal of the 20-round cap and the
 * 5/15-minute task wall, and they pin the behaviour that must survive:
 * STOP still cancels, and a timed-out request does not kill the task.
 *
 * The 5/15-minute wall lived inside the Android ViewModel, not the kernel, so
 * its test is a source check: it reads AgentViewModel.kt and proves the wall
 * and its constants are gone from the only place they existed. It is not a
 * six-minute runtime test; that needs the phone.
 */
class TaskNoCapsTest {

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

    private class ScriptedLlm(private val script: List<Llm.LlmResponse>) : Llm {
        override val label = "scripted"
        var calls = 0
        private var i = 0
        override suspend fun step(messages: List<Llm.Message>, tools: List<Llm.ToolSpec>): Llm.LlmResponse {
            calls++
            return script[i++]
        }
    }

    private class StepTool(override val maxCallsPerTask: Int = 100) : Tool {
        override val name = "step"
        override val description = "one step"
        override fun schema() = JsonObject().apply {
            addProperty("type", "object")
            add("properties", JsonObject().apply {
                add("x", JsonObject().apply { addProperty("type", "string") })
            })
            add("required", com.google.gson.JsonArray().apply { add("x") })
        }
        override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult =
            ToolResult(true, "stepped", 1)
    }

    private fun toolUse(index: Int) = Llm.LlmResponse.ToolUse(
        toolCalls = listOf(Llm.ToolCall("c-$index", "step", """{"x":"$index"}""")),
        reasoning = "step $index",
    )

    private fun kernel(sink: Sink, tools: List<Tool>) =
        CognitiveKernel(sink, tools, tmp.newFolder("out"))

    @Test
    fun `a task runs past twenty rounds`() = runTest {
        val sink = Sink()
        // 25 tool rounds, then the answer. The old loop stopped at round 20.
        val script = (0 until 25).map { toolUse(it) } +
            Llm.LlmResponse.Text("finished after every round", done = true)
        val result = kernel(sink, listOf(StepTool()))
            .run("t-25", "do the long job", ScriptedLlm(script), null)

        assertTrue("the task must finish, not hit a cap: ${result.answer}", result.ok)
        assertEquals("all 25 rounds must run, plus the answer round", 26, result.iterations)
        assertEquals("every tool round must execute", 25, result.toolCalls)
    }

    /**
     * A timed-out model request is reported and retried. It must not end the
     * task; the next request is allowed to answer and finish the work.
     */
    @Test
    fun `a timed out call does not kill the task`() = runTest {
        val sink = Sink()
        val llm = object : Llm {
            override val label = "slow-once"
            var calls = 0
            override suspend fun step(messages: List<Llm.Message>, tools: List<Llm.ToolSpec>): Llm.LlmResponse {
                calls++
                if (calls == 1) delay(300_000) // longer than the 240 s call budget
                return Llm.LlmResponse.Text("answered after the timeout", done = true)
            }
        }
        val result = kernel(sink, emptyList()).run("t-timeout", "q", llm, null)

        assertTrue("the task must carry on after a timed-out call: ${result.answer}", result.ok)
        assertTrue("the timeout must be reported in the trace", sink.episodes.any { it.first == "llm_timeout" })
        assertEquals("the retry must make a second request", 2, llm.calls)
    }

    /**
     * The owner asked to be told what long work is costing: rounds done,
     * requests used, and time so far.
     */
    @Test
    fun `progress reports rounds requests and time`() = runTest {
        val sink = Sink()
        val script = (0 until 12).map { toolUse(it) } +
            Llm.LlmResponse.Text("finished", done = true)
        val k = kernel(sink, listOf(StepTool()))

        val seen = mutableListOf<TraceStep>()
        val job = launch { k.trace.collect { seen += it } }
        runCurrent()
        val result = k.run("t-cost", "do the long job", ScriptedLlm(script), null)
        job.cancel()

        assertTrue(result.ok)
        val progress = seen.filterIsInstance<TraceStep.Progress>()
        assertTrue("a long task must report its cost", progress.isNotEmpty())
        val first = progress.first()
        assertTrue("rounds done must be measured", first.rounds >= 10)
        // The report is emitted at the start of round 10, before that
        // round's request, so exactly 9 requests have been used.
        assertEquals("requests used must be measured", 9, first.requests)
        assertTrue("time so far must not be negative", first.elapsedMs >= 0)
    }

    /**
     * A task that repeats the same successful call must stop and ask, not
     * spin. The three-strike failure breaker is a different rule and stays.
     */
    @Test
    fun `a repeated identical call stops and asks`() = runTest {
        val sink = Sink()
        val call = Llm.LlmResponse.ToolUse(
            toolCalls = listOf(Llm.ToolCall("same", "step", """{"x":"same"}""")),
            reasoning = "again",
        )
        val script = List(8) { call } + Llm.LlmResponse.Text("never reached", done = true)
        val result = kernel(sink, listOf(StepTool()))
            .run("t-repeat", "do the job", ScriptedLlm(script), null)

        assertFalse("a stuck task must stop, not spin", result.ok)
        assertEquals("stuck_repeating", result.error)
        assertTrue("it must ask the owner", result.answer.contains("Do you want me to continue"))
        assertEquals("the 5th identical call must not run", 4, result.toolCalls)
    }

    /** STOP must still cancel a running task, immediately. */
    @Test
    fun `stop still cancels a running task`() = runTest {
        val sink = Sink()
        val stuck = object : Tool {
            override val name = "stuck"
            override val description = "never returns"
            override fun schema() = JsonObject().apply { addProperty("type", "object") }
            override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult {
                delay(Long.MAX_VALUE)
                return ToolResult(true, "late", 1)
            }
        }
        val llm = ScriptedLlm(listOf(
            Llm.LlmResponse.ToolUse(
                toolCalls = listOf(Llm.ToolCall("c1", "stuck", "{}")),
                reasoning = "call the stuck tool",
            ),
        ))
        val k = kernel(sink, listOf(stuck))

        var cancelled = false
        val job = launch {
            try {
                k.run("t-stop", "q", llm, null)
            } catch (e: kotlinx.coroutines.CancellationException) {
                cancelled = true
            }
        }
        runCurrent()
        job.cancel()
        joinAll(job)

        assertTrue("STOP must propagate as cancellation", cancelled)
        assertTrue("the stop must be recorded",
            sink.episodes.any { it.first == "task_stopped" })
    }

    /**
     * Source check, not a runtime proof. The 5 and 15 minute walls were private
     * constants and a withTimeout around kernel.run inside the Android
     * ViewModel. This test proves those bytes are gone. A real task longer than
     * five minutes can only be proven on the owner's phone.
     */
    @Test
    fun `the send path has no five or fifteen minute wall`() {
        val candidates = listOf(
            File("src/main/java/host/vorv/AgentViewModel.kt"),
            File("app/src/main/java/host/vorv/AgentViewModel.kt"),
        )
        val source = candidates.firstOrNull { it.isFile }
        assertNotNull("AgentViewModel.kt not found from ${File(".").absolutePath}", source)
        val text = source!!.readText()

        assertFalse("the 5-minute cloud wall is still declared", text.contains("CLOUD_TASK_TIMEOUT_MS"))
        assertFalse("the 15-minute phone wall is still declared", text.contains("LOCAL_TASK_TIMEOUT_MS"))
        assertFalse(
            "the send path still wraps the kernel in a fixed wall",
            Regex("""withTimeout\(\s*timeoutMs\s*\)""").containsMatchIn(text),
        )
    }
}
