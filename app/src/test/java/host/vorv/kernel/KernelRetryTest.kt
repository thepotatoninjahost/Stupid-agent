package host.vorv.kernel

import com.google.gson.JsonObject
import host.vorv.data.entity.ToolCall
import host.vorv.llm.Llm
import host.vorv.llm.LlmHttpException
import host.vorv.tools.Tool
import host.vorv.tools.ToolContext
import host.vorv.tools.ToolResult
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

/**
 * One provider error, rate limit or network failure must not end the task.
 * The kernel retries with backoff and a plain status line, and only stops when
 * the retries are exhausted, with a clear reason and the work saved.
 */
class KernelRetryTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class ToolCallTool(private val onRun: () -> Unit = {}) : Tool {
        override val name = "file_write"
        override val description = "Write a file."
        override fun schema() = JsonObject().apply {
            addProperty("type", "object")
            add("properties", JsonObject().apply {
                add("x", JsonObject().apply { addProperty("type", "string") })
            })
            add("required", com.google.gson.JsonArray().apply { add("x") })
        }
        override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult {
            onRun()
            return ToolResult(true, "wrote it", 1)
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
    fun `a first-call rate limit is retried and the job finishes`() = runTest {
        val sink = Sink()
        var calls = 0
        val llm = object : Llm {
            override val label = "flaky-provider"
            override suspend fun step(
                messages: List<Llm.Message>,
                tools: List<Llm.ToolSpec>,
            ): Llm.LlmResponse {
                calls++
                if (calls == 1) throw LlmHttpException(429, "slow down")
                return if (calls == 2) toolUse("file_write", """{"x":"out.txt"}""")
                else Llm.LlmResponse.Text("Done. [cite:file:out.txt]", done = true)
            }
        }

        val result = kernel(sink, listOf(ToolCallTool()))
            .run("job-429", "Write out.txt in the workspace", llm, null)

        assertTrue("the first error must not end the job: ${result.answer}", result.ok)
        assertEquals(1, result.toolCalls)
        assertEquals("one failed call, then the tool call and the final answer", 3, calls)
        assertTrue("a retry must be recorded", sink.episodes.any { it.first == "llm_retry" })
    }

    @Test
    fun `a first-call network failure is retried and the job finishes`() = runTest {
        val sink = Sink()
        var calls = 0
        val llm = object : Llm {
            override val label = "flaky-network"
            override suspend fun step(
                messages: List<Llm.Message>,
                tools: List<Llm.ToolSpec>,
            ): Llm.LlmResponse {
                calls++
                if (calls == 1) throw IOException("connection reset")
                return if (calls == 2) toolUse("file_write", """{"x":"out.txt"}""")
                else Llm.LlmResponse.Text("Done. [cite:file:out.txt]", done = true)
            }
        }

        val result = kernel(sink, listOf(ToolCallTool()))
            .run("job-net", "Write out.txt in the workspace", llm, null)

        assertTrue("a network failure must not end the job: ${result.answer}", result.ok)
        assertEquals(1, result.toolCalls)
        assertEquals(3, calls)
    }

    @Test
    fun `repeated errors stop with a plain reason and keep the work done so far`() = runTest {
        val sink = Sink()
        var calls = 0
        var toolRuns = 0
        val llm = object : Llm {
            override val label = "broken-provider"
            override suspend fun step(
                messages: List<Llm.Message>,
                tools: List<Llm.ToolSpec>,
            ): Llm.LlmResponse {
                calls++
                if (calls == 1) return toolUse("file_write", """{"x":"out.txt"}""")
                throw IOException("HTTP 503: service unavailable")
            }
        }
        val k = kernel(sink, listOf(ToolCallTool { toolRuns++ }))
        val trace = mutableListOf<TraceStep>()
        val collector = launch(UnconfinedTestDispatcher(testScheduler)) {
            k.trace.collect { trace.add(it) }
        }

        val result = k.run("job-stop", "Write out.txt in the workspace", llm, null)
        collector.cancel()

        assertFalse("exhausted retries must stop the job", result.ok)
        assertEquals("the plain reason survives", "HTTP 503: service unavailable", result.error)
        assertEquals("three model attempts after the tool call", 4, calls)
        assertEquals("the tool ran once before the errors", 1, toolRuns)
        assertEquals("the work done before the failure is saved", 1, sink.toolCalls.size)
        assertTrue("the answer keeps the plain reason: ${result.answer}", result.answer.contains("service unavailable"))
        assertTrue("the answer says the work is saved: ${result.answer}", result.answer.contains("saved"))
        assertTrue(
            "each retry has a plain status line",
            trace.filterIsInstance<TraceStep.Error>().count {
                it.message.contains("retrying", ignoreCase = true)
            } >= 2,
        )
        assertTrue(
            "retries are logged",
            sink.episodes.count { it.first == "llm_retry" } >= 2,
        )
        assertTrue(
            "the final failure is logged with the task id and work count",
            sink.episodes.any {
                it.first == "error" && it.third.contains("job-stop") && it.third.contains("\"toolCalls\":1")
            },
        )
    }
}
