package host.vorv.kernel

import com.google.gson.JsonObject
import host.vorv.data.entity.ToolCall
import host.vorv.llm.Llm
import host.vorv.reason.SkillLibrary
import host.vorv.tools.Citation
import host.vorv.tools.Tool
import host.vorv.tools.ToolContext
import host.vorv.tools.ToolResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Shared tool dispatch: validation, limits, timeout, output persistence, citations and skill recording. */
class ToolExecutorTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class FakeSink : KernelEventSink {
        val calls = mutableListOf<ToolCall>()
        val skillResults = mutableListOf<Pair<String, Boolean>>()
        override suspend fun logEpisode(kind: String, summary: String, detailsJson: String) {}
        override suspend fun insertToolCall(call: ToolCall) { calls += call }
        override suspend fun recordSkillResult(toolName: String, ok: Boolean) {
            skillResults += toolName to ok
        }
        override suspend fun setTaskIterations(taskId: String, iterations: Int) {}
    }

    private class TestTool(
        override val name: String = "echo",
        override val description: String = "test tool",
        override val timeoutMs: Long = 60_000L,
        override val maxCallsPerTask: Int = 20,
        private val body: suspend (JsonObject, ToolContext) -> ToolResult = { input, _ ->
            ToolResult(true, "got ${input.toString()}", 1, citation = Citation("exec", "call-1", "test"))
        },
    ) : Tool {
        override fun schema() = JsonObject().apply {
            addProperty("type", "object")
            add("properties", JsonObject().apply {
                add("count", JsonObject().apply { addProperty("type", "integer") })
                add("text", JsonObject().apply { addProperty("type", "string") })
            })
            add("required", com.google.gson.JsonArray().apply { add("count") })
        }
        override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult = body(input, ctx)
    }

    private fun call(args: String, name: String = "echo") = Llm.ToolCall("c1", name, args)

    @Test
    fun `schema coercion and validation gate execution`() = runTest {
        val sink = FakeSink()
        var seen: JsonObject? = null
        val tool = TestTool { input, _ ->
            seen = input
            ToolResult(true, "ok", 1)
        }
        val executor = ToolExecutor(listOf(tool), sink, tmp.newFolder("out"))

        val good = executor.execute(call("""{"count":"7"}"""), "t1", 1, 1, null)
        assertEquals(ToolExecutor.Kind.EXECUTED, good.kind)
        assertTrue("string integer must be coerced", seen!!.get("count").asInt == 7)
        assertEquals(1, sink.calls.size)
        assertEquals("{\"ok\":true,\"output\":\"ok\"}", good.toolMessage.content)

        val bad = executor.execute(call("""{"text":"no count"}"""), "t1", 1, 2, null)
        assertEquals(ToolExecutor.Kind.INVALID_ARGUMENTS, bad.kind)
        assertTrue(bad.toolMessage.content.contains("missing required argument 'count'"))
        assertFalse("invalid args must not run", sink.calls.size > 1)
    }

    @Test
    fun `rate limit, unknown tool and timeout are reported honestly`() = runTest {
        val sink = FakeSink()
        val slow = TestTool(name = "slow", timeoutMs = 100L, maxCallsPerTask = 1) { _, _ ->
            delay(5_000)
            ToolResult(true, "never", 0)
        }
        val executor = ToolExecutor(listOf(slow), sink, tmp.newFolder("out"))
        val rateCounts = HashMap<String, Int>()

        val unknown = executor.execute(call("{}", "nope"), "t1", 1, 1, null, rateCounts = rateCounts)
        assertEquals(ToolExecutor.Kind.UNKNOWN_TOOL, unknown.kind)
        assertTrue(unknown.toolMessage.content.contains("Unknown tool"))

        val timedOut = executor.execute(call("""{"count":1}""", "slow"), "t1", 1, 1, null, rateCounts = rateCounts)
        assertEquals(ToolExecutor.Kind.EXECUTED, timedOut.kind)
        assertFalse(timedOut.result!!.ok)
        assertTrue(timedOut.result!!.error!!.contains("timed out"))
        assertEquals(1, sink.calls.size)
        assertTrue(sink.calls.single().errorMessage!!.contains("timed out"))

        val limited = executor.execute(call("""{"count":2}""", "slow"), "t1", 1, 2, null, rateCounts = rateCounts)
        assertEquals(ToolExecutor.Kind.RATE_LIMITED, limited.kind)
        assertTrue(limited.toolMessage.content.contains("Rate limit"))
        assertEquals("limited call must not be logged", 1, sink.calls.size)
    }

    @Test
    fun `long output is persisted with preview, path and citation capture`() = runTest {
        val sink = FakeSink()
        val big = "x".repeat(5000)
        val tool = TestTool { _, _ ->
            ToolResult(true, big, 1, citation = Citation("exec", "id-99", "done"))
        }
        val skill = SkillLibrary()
        val executor = ToolExecutor(listOf(tool), sink, tmp.newFolder("out"), skill)

        val out = executor.execute(
            call("""{"count":3}"""), "t-long", 2, 1, null,
            rateCounts = HashMap(),
        )
        assertEquals(ToolExecutor.Kind.EXECUTED, out.kind)
        assertEquals(2000, out.preview!!.length)
        val file = File(out.outputFilePath!!)
        assertTrue(file.exists())
        assertEquals(5000, file.readText().length)
        assertTrue(file.name.contains("2_1_echo"))
        assertTrue(out.toolMessage.content.contains("output_truncated"))
        assertTrue(out.toolMessage.content.contains("id-99"))
        assertEquals("id-99", out.result!!.citation!!.ref)
        assertEquals(1, sink.calls.size)
        assertEquals("echo", sink.calls.single().toolName)
        assertEquals("echo", sink.skillResults.single().first)

        val promoted = skill.completeTask("t-long", "Long echo", taskOk = true)
        assertNotNull("executor recorded the real tool step for the skill library", promoted)
        assertEquals("t-long", promoted!!.verifiedTaskId)
    }
}
