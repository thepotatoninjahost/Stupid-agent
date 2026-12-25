package host.vorv.reason

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Device finding: after the user's correction, the model called memory_write
 * with "moved to the metal cabinet (no longer in the wooden crate)". The old
 * extractor kept the parenthetical inside the object, creating a second belief
 * that outranked the corrected one.
 */
class ReasoningRewriteTest {

    @Test
    fun `a model memory_write correction with a parenthetical does not create a second object`() {
        val core = ReasoningCore()
        core.ingestUserMessage("The garden key is in the wooden crate.", taskId = "t1", now = 1_000L)
        core.ingestUserMessage("No, the garden key moved to the metal cabinet.", taskId = "t2", now = 2_000L)
        core.observeToolResult(
            toolName = "memory_write",
            inputJson = """{"topic":"key","content":"The garden key moved to the metal cabinet (no longer in the wooden crate)."}""",
            output = "Stored memory: 'key' (id=rewrite1)",
            ok = true,
            taskId = "t2",
            citationRef = "rewrite1",
            now = 2_100L,
        )
        val answer = core.query("Where is the garden key?", now = 2_200L)
        assertTrue(answer.toString(), answer is InferenceResult.Proven)
        assertEquals("metal cabinet", (answer as InferenceResult.Proven).term.objectValue)
        assertEquals(
            "the parenthetical must not create a third belief",
            2,
            core.store.all().count { it.term.subject == "garden key" },
        )
    }
}
