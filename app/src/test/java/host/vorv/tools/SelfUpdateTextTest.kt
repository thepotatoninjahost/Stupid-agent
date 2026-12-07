package host.vorv.tools

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #187: the consent dialog and the commit message were ordinary Kotlin strings
 * containing `\\n`, which is a backslash and an `n`, not a line break. The
 * owner read a wall of escape sequences, and every self-change commit message
 * contained them too.
 */
class SelfUpdateTextTest {

    @Test
    fun `the push consent uses real line breaks`() {
        val text = selfChangeConsent("fix the crash on start", "  • MainActivity.kt")
        assertTrue("the message must be on its own lines", text.contains("\n\nfix the crash on start\n\n"))
        assertFalse("no literal backslash-n may reach the dialog", text.contains("\\n"))
    }

    @Test
    fun `the commit message uses real line breaks`() {
        val text = selfChangeCommitMessage("fix the crash on start")
        assertTrue(text.startsWith("Self-change: fix the crash on start\n\n"))
        assertFalse("no literal backslash-n may reach the commit", text.contains("\\n"))
    }
}
