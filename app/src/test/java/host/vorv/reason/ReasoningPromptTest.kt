package host.vorv.reason

import org.junit.Assert.assertTrue
import org.junit.Test

/** The budgeted prompt section: complete truth in the store, honest cut in the prompt. */
class ReasoningPromptTest {

    @Test
    fun `the section names beliefs, confidence and evidence ids`() {
        val core = ReasoningCore()
        core.ingestUserMessage("The spare key is in the blue box.", now = 1_000L)
        val text = core.promptSection("Where is the spare key?", localEngine = false, now = 1_100L)
        assertTrue(text.contains("spare key"))
        assertTrue(text.contains("blue box"))
        assertTrue(text.contains("confidence"))
        assertTrue(text.contains("evidence"))
    }

    @Test
    fun `a local prompt is capped and marks the cut, keeping the truth in the store`() {
        val core = ReasoningCore()
        for (i in 0 until 40) {
            core.assert(Term.of("long subject $i", "located-in", "long place $i"), EvidenceSource.USER, at = 1_000L)
        }
        val text = core.promptSection("Where is long subject 20?", localEngine = true, now = 1_100L)
        assertTrue("section length ${text.length}", text.length <= 600)
        assertTrue(text.contains("truncated"))
        assertEquals(40, core.store.all().size)
    }

    private fun assertEquals(expected: Int, actual: Int) {
        org.junit.Assert.assertEquals(expected, actual)
    }
}
