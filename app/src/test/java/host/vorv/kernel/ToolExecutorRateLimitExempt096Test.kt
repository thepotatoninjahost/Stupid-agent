package host.vorv.kernel

import com.google.gson.JsonObject
import host.vorv.data.entity.ToolCall
import host.vorv.llm.Llm
import host.vorv.tools.Tool
import host.vorv.tools.ToolContext
import host.vorv.tools.ToolResult
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.Rule
import java.io.File

/**
 * 0.9.96: the per-task budget was spent by calls that changed nothing.
 *
 * The kernel keeps one counter per tool, and every call incremented it. A
 * READ-ONLY call — 'status', 'read_source', 'check' — was charged against the
 * same counter as the mutating calls, so the owner saw "self_update already
 * called 3 times this task (max 3)" after a single read and the install that
 * follows never ran.
 *
 * A tool that says a call is exempt spends nothing, and the counter must
 * stay where it was.
 */
class ToolExecutorRateLimitExempt096Test {

    @get:Rule
    val tmp = TemporaryFolder()

    private class FakeSink : KernelEventSink {
        override suspend fun logEpisode(kind: String, summary: String, detailsJson: String) {}
        override suspend fun insertToolCall(call: ToolCall) {}
        override suspend fun recordSkillResult(toolName: String, ok: Boolean) {}
        override suspend fun setTaskIterations(taskId: String, iterations: Int) {}
    }

    private class MixedTool : Tool {
        override val name = "mixed"
        override val description = "a tool with a read action and a write action"
        override val maxCallsPerTask = 2
        override fun schema() = JsonObject().apply {
            addProperty("type", "object")
            add("properties", JsonObject().apply {
                add("action", JsonObject().apply { addProperty("type", "string") })
            })
            add("required", com.google.gson.JsonArray().apply { add("action") })
        }
        override fun exemptFromRateLimit(input: JsonObject): Boolean =
            input.get("action")?.asString == "read"
        override suspend fun run(input: JsonObject, ctx: ToolContext) =
            ToolResult(true, "done", 1)
    }

    private fun call(action: String) = Llm.ToolCall("c", "mixed", """{"action":"$action"}""")

    @Test
    fun `a read does not spend the budget and a write does`() = runTest {
        val executor = ToolExecutor(listOf(MixedTool()), FakeSink(), tmp.newFolder("out"))
        val counts = HashMap<String, Int>()

        // Two reads: the budget is 2, and both must still run.
        repeat(2) { i ->
            val out = executor.execute(call("read"), "t1", 1, i + 1, null, rateCounts = counts)
            assertEquals(ToolExecutor.Kind.EXECUTED, out.kind)
        }
        assertEquals("a read must not spend the budget", 0, counts["mixed"] ?: 0)

        // Now the writes: the budget is 2, so two writes run and the third is refused.
        val first = executor.execute(call("write"), "t1", 1, 3, null, rateCounts = counts)
        assertEquals(ToolExecutor.Kind.EXECUTED, first.kind)
        val second = executor.execute(call("write"), "t1", 1, 4, null, rateCounts = counts)
        assertEquals(ToolExecutor.Kind.EXECUTED, second.kind)
        val third = executor.execute(call("write"), "t1", 1, 5, null, rateCounts = counts)
        assertEquals(ToolExecutor.Kind.RATE_LIMITED, third.kind)
        assertTrue(third.toolMessage.content.contains("Rate limit"))
    }

    @Test
    fun `a read still runs after the writes have spent the budget`() = runTest {
        val executor = ToolExecutor(listOf(MixedTool()), FakeSink(), tmp.newFolder("out"))
        val counts = HashMap<String, Int>()

        repeat(2) {
            executor.execute(call("write"), "t1", 1, 1, null, rateCounts = counts)
        }
        assertEquals(2, counts["mixed"])

        val read = executor.execute(call("read"), "t1", 1, 2, null, rateCounts = counts)
        assertEquals(
            "a read changes nothing, so a spent budget must not refuse it",
            ToolExecutor.Kind.EXECUTED,
            read.kind,
        )
        assertEquals("a read must not spend the budget", 2, counts["mixed"])
    }
}
