package host.vorv.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException

/**
 * One honest sentence about why a tool failed.
 *
 * The phone showed "web_search failed: browser_automate failed: null". That
 * names two tools and says NOTHING about the cause — the worst possible
 * failure report. The cause was there (an exception), but `e.message` is null
 * for plenty of exceptions, and the old code interpolated it raw.
 */
class FailureReasonTest {

    @Test
    fun `an exception with no message still names its type`() {
        val reason = FailureReason.of(IllegalStateException())

        assertEquals("IllegalStateException", reason)
        assertFalse("the reason must never end in a bare null", reason.endsWith(": null"))
    }

    @Test
    fun `an exception with a message names the type and the message`() {
        val reason = FailureReason.of(IOException("the search page did not load"))

        assertEquals("IOException: the search page did not load", reason)
    }

    @Test
    fun `a null pointer is named, not printed as null`() {
        val reason = FailureReason.of(NullPointerException())

        assertEquals("NullPointerException", reason)
        assertFalse(reason.endsWith(": null"))
    }

    @Test
    fun `the tool sentence names the tool and the reason`() {
        val sentence = FailureReason.sentence("browser_automate", IllegalStateException())

        assertEquals("browser_automate failed: IllegalStateException", sentence)
        assertTrue(sentence.contains("browser_automate"))
    }

    /**
     * A source check, not a runtime proof: the phone's "web_search failed:
     * browser_automate failed: null" could only come from a raw
     * `${e.message}` in one of those two files. The raw interpolation is
     * banned there, so a failure reason can never end in a bare null again.
     */
    @Test
    fun `the web tools do not interpolate a raw exception message`() {
        val candidates = listOf(
            File("src/main/java/host/vorv/tools/WebTools.kt"),
            File("app/src/main/java/host/vorv/tools/WebTools.kt"),
            File("src/main/java/host/vorv/tools/BrowserAutomateTool.kt"),
            File("app/src/main/java/host/vorv/tools/BrowserAutomateTool.kt"),
        )
        val sources = candidates.filter { it.isFile }.map { it.readText() }
        assertTrue("the tool sources were not found from ${File(".").absolutePath}", sources.isNotEmpty())

        for (text in sources) {
            assertFalse(
                "a raw exception message must not be interpolated into a failure reason",
                Regex("""\$\{\s*e\.message\s*}""").containsMatchIn(text),
            )
        }
    }
}
