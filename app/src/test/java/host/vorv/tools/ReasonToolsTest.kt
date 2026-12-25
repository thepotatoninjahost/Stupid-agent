package host.vorv.tools

import com.google.gson.JsonObject
import host.vorv.reason.ReasoningCore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Belief tools read and write the real reasoning core; model proposals stay quarantined. */
class ReasonToolsTest {

    private val ctx = ToolContext(taskId = "task-tools", iteration = 1, workspaceUri = null, confirm = null)
    private fun input(vararg pairs: Pair<String, Any>): JsonObject = JsonObject().apply {
        pairs.forEach { (k, v) ->
            when (v) {
                is Boolean -> addProperty(k, v)
                is Number -> addProperty(k, v)
                else -> addProperty(k, v.toString())
            }
        }
    }

    @Test
    fun `model proposal is quarantined until corroborated, then query cites real evidence`() = runBlocking {
        val core = ReasoningCore()
        val assertTool = BeliefAssertTool(core, now = { 1_000L })
        val queryTool = BeliefQueryTool(core, now = { 1_100L })

        val proposed = assertTool.run(
            input("subject" to "vault key", "relation" to "located-in", "object" to "brass box"), ctx,
        )
        assertTrue(proposed.output, proposed.ok)
        assertTrue("model-only proposal must say it is quarantined", proposed.output.contains("quarantined"))
        val speculative = queryTool.run(input("question" to "Where is the vault key?"), ctx)
        assertTrue("no corroboration means no answer: ${speculative.output}", speculative.output.startsWith("Unknown:"))

        core.ingestUserMessage("Remember that the vault key is in the brass box.", now = 2_000L)
        val corroborated = assertTool.run(
            input("subject" to "vault key", "relation" to "located-in", "object" to "brass box"), ctx,
        )
        assertTrue(corroborated.ok)
        assertFalse(corroborated.output.contains("quarantined"))
        val answered = queryTool.run(input("question" to "Where is the vault key?"), ctx)
        assertTrue(answered.output, answered.ok)
        assertTrue(answered.output.contains("vault key is in the brass box"))
        assertTrue(answered.output.contains("stored belief"))
        assertTrue(answered.output.contains("evidence:"))
        assertTrue("real citation id", answered.citation?.type == "memory" && !answered.citation?.ref.isNullOrBlank())

        // A different fact must produce a different answer, never a hardcoded string.
        core.ingestUserMessage("Remember that the garden hose is in the tool shed.", now = 3_000L)
        val other = queryTool.run(input("question" to "Where is the garden hose?"), ctx)
        assertTrue(other.output.contains("garden hose is in the tool shed"))
    }

    @Test
    fun `retract tool stamps evidence and query becomes unknown`() = runBlocking {
        val core = ReasoningCore()
        val assertTool = BeliefAssertTool(core, now = { 1_000L })
        val queryTool = BeliefQueryTool(core, now = { 1_100L })
        val retractTool = BeliefRetractTool(core, now = { 2_000L })

        core.ingestUserMessage("Remember that the lantern is in the shed.", now = 1_000L)
        assertEquals("proven before retract",
            true, queryTool.run(input("question" to "Where is the lantern?"), ctx).output.contains("lantern is in the shed"))

        val retracted = retractTool.run(
            input("subject" to "lantern", "relation" to "located-in", "object" to "shed"), ctx,
        )
        assertTrue(retracted.output, retracted.ok)
        assertTrue(retracted.output.contains("active evidence now 0"))
        val after = queryTool.run(input("question" to "Where is the lantern?"), ctx)
        assertTrue(after.output, after.output.startsWith("Unknown:"))

        val again = assertTool.run(
            input("subject" to "lantern", "relation" to "located-in", "object" to "shed"), ctx,
        )
        assertTrue(again.ok)
        assertTrue("still quarantined after retract", again.output.contains("quarantined"))
    }

    @Test
    fun `retract tool refuses an unknown belief instead of inventing success`() = runBlocking {
        val retractTool = BeliefRetractTool(ReasoningCore(), now = { 1_000L })
        val result = retractTool.run(
            input("subject" to "missing item", "relation" to "located-in", "object" to "nowhere"), ctx,
        )
        assertFalse(result.ok)
        assertTrue(result.error!!.contains("No belief exists"))
    }

    private fun Any?.contains(text: String): Boolean = this is String && contains(text, ignoreCase = true)
}
