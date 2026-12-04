package host.vorv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #179: a crashed boot with no Java report still gets a dialog body.
 *
 * A native death (JNI, WebView, the Linux guest) leaves no crash_logs file,
 * and the dialog was gated on that file's text, so the owner saw nothing.
 */
class CrashFallbackTextTest {

    @Test
    fun `a native death with no report still gets an explanation`() {
        val body = crashFallbackText(
            previousBootCrashed = true,
            crashLogText = null,
            previousTrace = "step=bind_watchdog",
            verdict = "watchdog",
        )

        assertTrue("a body must exist for a crashed boot", body != null)
        assertTrue("it names the native-death shape", body!!.contains("native crash"))
        assertTrue("it keeps the evidence", body.contains("watchdog"))
        assertTrue("it keeps the last breadcrumbs", body.contains("bind_watchdog"))
    }

    @Test
    fun `a Java report is shown unchanged`() {
        val report = "java.lang.RuntimeException: boom\n\tat host.vorv.MainActivity"
        assertEquals(
            report,
            crashFallbackText(
                previousBootCrashed = true,
                crashLogText = report,
                previousTrace = "trace",
                verdict = "java report",
            ),
        )
    }

    @Test
    fun `a clean boot shows no dialog`() {
        assertNull(
            crashFallbackText(
                previousBootCrashed = false,
                crashLogText = null,
                previousTrace = "trace",
                verdict = null,
            ),
        )
    }
}
