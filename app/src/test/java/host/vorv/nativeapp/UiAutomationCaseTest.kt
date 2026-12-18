package host.vorv.nativeapp

import host.vorv.nativeapp.UiAutomationService.Companion.labelMatches
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Device finding: the Notes fixture draws its "New note" button as "NEW NOTE"
 * through the platform button theme, so native_test could not click the label
 * named in the app's own resources.
 */
class UiAutomationCaseTest {

    @Test
    fun `an upper-cased button label matches the app title`() {
        assertTrue(labelMatches("NEW NOTE", "New note", exact = false))
        assertTrue(labelMatches("NEW NOTE", "New note", exact = true))
        assertTrue(labelMatches("My notes", "my notes", exact = false))
    }

    @Test
    fun `unrelated labels still do not match`() {
        assertFalse(labelMatches("SETTINGS", "About", exact = false))
        assertFalse(labelMatches(null, "About", exact = false))
    }
}
