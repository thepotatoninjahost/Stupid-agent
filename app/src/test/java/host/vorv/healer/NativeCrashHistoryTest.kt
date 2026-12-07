package host.vorv.healer

import android.app.ApplicationExitInfo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The old crash reports said "unknown" because they had no way to ask the OS.
 * These pin the honest report shape: Android's own reason is stated as fact,
 * and a missing trace is named as missing.
 */
class NativeCrashHistoryTest {

    private fun exit(trace: String?, note: String?) = NativeCrashHistory.Exit(
        timestampMs = 1_700_000_000_000,
        reason = ApplicationExitInfo.REASON_CRASH_NATIVE,
        reasonName = NativeCrashHistory.reasonName(ApplicationExitInfo.REASON_CRASH_NATIVE),
        description = "signal 11 (SIGSEGV)",
        processName = "host.vorv",
        trace = trace,
        traceUnavailableReason = note,
    )

    @Test
    fun `a native crash is named as such`() {
        assertTrue(NativeCrashHistory.reasonName(ApplicationExitInfo.REASON_CRASH_NATIVE).contains("NATIVE"))
        assertTrue(NativeCrashHistory.reasonName(ApplicationExitInfo.REASON_ANR).contains("ANR"))
        assertTrue(NativeCrashHistory.reasonName(ApplicationExitInfo.REASON_LOW_MEMORY).contains("LOW_MEMORY"))
    }

    @Test
    fun `a report with an OS tombstone is labelled real and quotes it`() {
        val text = NativeCrashHistory.format(exit("*** *** ***\npid: 1234, tid: 1234 >>> host.vorv <<<", null))
        assertTrue(text.contains("REAL"))
        assertTrue(text.contains("pid: 1234"))
        assertTrue(text.contains("SIGSEGV"))
        assertTrue(text.contains("host.vorv"))
    }

    @Test
    fun `a report without a tombstone says the trace is missing, not guessed`() {
        val text = NativeCrashHistory.format(exit(null, "Android kept no trace for this exit"))
        assertTrue(text.contains("No trace from the OS"))
        assertTrue(text.contains("not a guess"))
    }

    @Test
    fun `a long tombstone keeps its end, where the abort message is`() {
        val tail = "*** abort message ***\nbacktrace: #0 pc 0001"
        val kept = NativeCrashHistory.traceTail("x".repeat(70_000) + tail, cap = 60_000)
        assertTrue("the end of the tombstone was dropped", kept.endsWith(tail))
        assertTrue(kept.contains("omitted from the top"))
        assertFalse(kept.startsWith("x"))
    }

    // A-120: latestCrash filters on `crashed`; deleting INITIALIZATION_FAILURE
    // from that property used to skip the one record that explained a death.
    @Test
    fun `the exit reasons that count as a crash are named`() {
        fun crashed(reason: Int) = NativeCrashHistory.Exit(
            timestampMs = 1L, reason = reason, reasonName = "x", description = "",
            processName = "host.vorv", trace = null, traceUnavailableReason = null,
        ).crashed

        assertTrue(crashed(ApplicationExitInfo.REASON_CRASH))
        assertTrue(crashed(ApplicationExitInfo.REASON_CRASH_NATIVE))
        assertTrue(crashed(ApplicationExitInfo.REASON_ANR))
        assertTrue("an initialization failure is a crash", crashed(ApplicationExitInfo.REASON_INITIALIZATION_FAILURE))
        assertFalse(crashed(ApplicationExitInfo.REASON_LOW_MEMORY))
        assertFalse(crashed(ApplicationExitInfo.REASON_USER_REQUESTED))
    }

    @Test
    fun `an unknown exit reason keeps the number`() {
        assertTrue(NativeCrashHistory.reasonName(4242).contains("4242"))
    }
}
