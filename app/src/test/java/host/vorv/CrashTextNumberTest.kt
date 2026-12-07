package host.vorv

import host.vorv.healer.CrashText
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #206: VorvApplication put the crash number into the worker's input and the
 * worker never read it. The report must carry the number that decided safe
 * mode, and a report without one must not invent it.
 */
class CrashTextNumberTest {

    private fun report(number: Int?): String = CrashText.format(
        threadName = "main",
        exceptionClass = "java.lang.IllegalStateException",
        message = "boom",
        stackTrace = "at host.vorv.X(X.kt:1)",
        bootTrace = "",
        crashNumber = number,
    )

    @Test
    fun `the crash number reaches the report`() {
        assertTrue(report(7).contains("Crash number: 7"))
    }

    @Test
    fun `a missing number is not invented`() {
        assertFalse(report(null).contains("Crash number:"))
        assertFalse(report(0).contains("Crash number:"))
    }
}
