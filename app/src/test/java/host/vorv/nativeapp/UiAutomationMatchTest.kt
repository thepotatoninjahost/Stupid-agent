package host.vorv.nativeapp

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A "click Save" step must pick the Save button even when an earlier text
 * paragraph happens to contain the word "Save".
 */
class UiAutomationMatchTest {

    @Test
    fun exactButtonLabelWinsOverSentenceContainingIt() {
        val labels = listOf(
            "Fill in the fields below, then tap Save.",
            "SAVE",
            "BACK",
        )
        val picked = UiAutomationService.bestLabelMatch("Save", exact = false, items = labels) { listOf(it) }
        assertEquals("SAVE", picked)
    }

    @Test
    fun substringStillMatchesWhenNoExactLabelExists() {
        val labels = listOf("Fill in the fields below, then tap Save.", "BACK")
        val picked = UiAutomationService.bestLabelMatch("Save", exact = false, items = labels) { listOf(it) }
        assertEquals("Fill in the fields below, then tap Save.", picked)
    }

    @Test
    fun exactLookupNeverAcceptsASentence() {
        val labels = listOf("Fill in the fields below, then tap Save.", "BACK")
        val picked = UiAutomationService.bestLabelMatch("Save", exact = true, items = labels) { listOf(it) }
        assertEquals(null, picked)
    }
}
