package host.vorv.healer

import android.app.ApplicationExitInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The rule that decides whether "Vorv crashed last time" is allowed to appear.
 *
 * The owner's report was the spec: an unfinished boot is not a crash. The app
 * said it crashed when it had simply been closed, and the dialog's own text
 * admitted there was no crash record anywhere.
 */
@RunWith(RobolectricTestRunner::class)
class DeathEvidenceTest {

    private val bootStart = 1_000_000L

    // A-118: `of` is the only entry the app uses; every other case drove the
    // pure rule. These create real files and show which names count.
    @Test
    fun `of ignores handled and synthesized crash reports`() {
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val dir = java.io.File(ctx.getExternalFilesDir(null), "crash_logs").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val start = System.currentTimeMillis() - 60_000
        java.io.File(dir, "handled_old.txt").writeText("x")
        java.io.File(dir, "crash_synthesized_old.txt").writeText("x")

        val ignored = DeathEvidence.of(ctx, start)
        assertFalse("a handled report is not evidence", ignored.crashed)

        java.io.File(dir, "real.txt").writeText("x")
        val real = DeathEvidence.of(ctx, start)
        assertTrue("a report written during the session is evidence", real.crashed)
        assertTrue(real.detail.contains("Java crash report"))
    }

    @Test
    fun `an unfinished boot with no record anywhere is not a crash`() {
        val v = DeathEvidence.decide(bootStart, null, null, null, null)
        assertFalse(v.crashed)
        assertTrue(v.detail.contains("nothing says it crashed"))
    }

    @Test
    fun `the user closing the app is not a crash`() {
        val v = DeathEvidence.decide(
            bootStart,
            ApplicationExitInfo.REASON_USER_REQUESTED,
            bootStart + 5_000,
            null,
            null,
        )
        assertFalse(v.crashed)
        assertTrue(v.detail.contains("ended, not crashed"))
    }

    @Test
    fun `the system reclaiming the process is not a crash`() {
        val v = DeathEvidence.decide(
            bootStart,
            ApplicationExitInfo.REASON_LOW_MEMORY,
            bootStart + 5_000,
            null,
            null,
        )
        assertFalse(v.crashed)
    }

    @Test
    fun `a native crash recorded after the boot started is a crash`() {
        val v = DeathEvidence.decide(
            bootStart,
            ApplicationExitInfo.REASON_CRASH_NATIVE,
            bootStart + 5_000,
            null,
            null,
        )
        assertTrue(v.crashed)
        assertTrue(v.detail.contains("CRASH"))
    }

    @Test
    fun `a crash record from an earlier session proves nothing about this one`() {
        val v = DeathEvidence.decide(
            bootStart,
            ApplicationExitInfo.REASON_CRASH,
            bootStart - 60_000,
            null,
            null,
        )
        assertFalse(v.crashed)
    }

    @Test
    fun `a java crash report written during the session is a crash`() {
        val v = DeathEvidence.decide(bootStart, null, null, bootStart + 1_000, null)
        assertTrue(v.crashed)
        assertTrue(v.detail.contains("Java crash report"))
    }

    @Test
    fun `a watchdog death detection during the session is a crash`() {
        val v = DeathEvidence.decide(bootStart, null, null, null, bootStart + 1_000)
        assertTrue(v.crashed)
        assertTrue(v.detail.contains("watchdog"))
    }

    @Test
    fun `a java report older than the session is not evidence`() {
        val v = DeathEvidence.decide(bootStart, null, null, bootStart - 1_000, null)
        assertFalse(v.crashed)
    }

    @Test
    fun `without an epoch stamp no dated record can be tied to the session`() {
        // 5_000 is not "current": it is a 1970 timestamp. The old rule accepted
        // it because there was no start to compare with, so any old crash
        // record proved "the last session crashed" (#34).
        val v = DeathEvidence.decide(
            null,
            ApplicationExitInfo.REASON_CRASH,
            5_000L,
            5_000L,
            5_000L,
        )
        assertFalse(v.crashed)
        assertTrue(v.detail, v.detail.contains("start was not recorded"))
    }

    @Test
    fun `boot start epoch is read from the trace when it was recorded`() {
        val section = """
            [07:14:43.412] BOOT_STARTED — pid=21408 install=abc epoch=1763200483412
            [07:14:43.425] hotpatch_load_begin
        """.trimIndent()
        assertEquals(1763200483412L, host.vorv.BootTracer.sectionStartEpoch(section))
    }

    @Test
    fun `a trace without an epoch stamp reports none instead of guessing`() {
        val section = "[07:14:43.412] BOOT_STARTED — pid=21408 install=abc"
        assertNull(host.vorv.BootTracer.sectionStartEpoch(section))
    }

    @Test
    fun `a system kill for memory is reported as a kill, not a crash and not a shrug`() {
        // 17 is REASON_MEMORY_LIMITER, the documented value on Android 17.
        for (reason in listOf(ApplicationExitInfo.REASON_LOW_MEMORY, ApplicationExitInfo.REASON_SIGNALED, 17)) {
            val v = DeathEvidence.decide(bootStart, reason, bootStart + 1_000, null, null)
            assertFalse("$reason must not be called a crash", v.crashed)
            assertTrue("$reason must name the kill: ${v.detail}", v.detail.contains("system kill"))
        }
    }

    @Test
    fun `an unexplained exit stays unexplained`() {
        val v = DeathEvidence.decide(bootStart, ApplicationExitInfo.REASON_OTHER, bootStart + 1_000, null, null)
        assertFalse(v.crashed)
        assertTrue(v.detail, v.detail.contains("ended, not crashed"))
        assertFalse(v.detail, v.detail.contains("system kill"))
    }

    @Test
    fun `an unreadable exit history says so instead of claiming no record`() {
        val v = DeathEvidence.decide(
            bootStart,
            null,
            null,
            null,
            null,
            osUnavailable = "SecurityException: denied",
        )
        assertFalse(v.crashed)
        assertTrue(v.detail, v.detail.contains("could not be read"))
        assertFalse(v.detail, v.detail.contains("kept no exit record"))
    }

    @Test
    fun `the memory limiter reason has a name instead of a bare number`() {
        assertTrue(NativeCrashHistory.reasonName(17).contains("MEMORY_LIMITER"))
    }
}
