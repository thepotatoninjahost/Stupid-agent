package host.vorv.healer

import android.app.ApplicationExitInfo
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/**
 * [DeathEvidence.ofExit] against a real (fake) device filesystem.
 *
 * This is the function the app now uses to decide "did Vorv crash?", and the
 * one that used to be gated on "the previous boot did not finish". The gate
 * was the bug: BOOT_COMPLETE is written when the first frame is drawn, so a
 * crash that happened later — while a task was running — was never looked at.
 *
 * These tests write the same artifacts the phone produces and check that the
 * evidence decides, with no assumption about the boot trace.
 */
@RunWith(RobolectricTestRunner::class)
class DeathEvidenceOfExitTest {

    private val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()

    private fun crashLogDir(): File =
        File(ctx.getExternalFilesDir(null), "crash_logs").apply { mkdirs() }

    @Before
    fun clear() {
        crashLogDir().listFiles()?.forEach { it.delete() }
    }

    @Test
    fun `a crash report written during the session is a crash`() {
        val start = System.currentTimeMillis() - 1_000
        File(crashLogDir(), "crash_real.txt").writeText("java.lang.IllegalStateException: boom")
        val v = DeathEvidence.ofExit(ctx, start)
        assertTrue("a crash report from that session is a crash: ${v.detail}", v.crashed)
        assertTrue(v.endedAbnormally)
    }

    @Test
    fun `a crash report from an earlier session proves nothing`() {
        val start = System.currentTimeMillis() + 60_000
        File(crashLogDir(), "crash_old.txt").writeText("java.lang.IllegalStateException: boom")
        val v = DeathEvidence.ofExit(ctx, start)
        assertFalse(
            "last week's report is not this session's crash: ${v.detail}",
            v.crashed,
        )
    }

    @Test
    fun `no evidence at all is not a crash`() {
        val v = DeathEvidence.ofExit(ctx, System.currentTimeMillis() - 1_000)
        assertFalse(v.crashed)
        assertFalse(v.endedAbnormally)
    }

    @Test
    fun `a handled report is not evidence`() {
        val start = System.currentTimeMillis() - 1_000
        File(crashLogDir(), "handled_old.txt").writeText("handled")
        val v = DeathEvidence.ofExit(ctx, start)
        assertFalse(v.crashed)
    }

    @Test
    fun `a watchdog detection during the session is a crash`() {
        val start = System.currentTimeMillis() - 1_000
        val dir = File(ctx.getExternalFilesDir(null), "watchdog").apply { mkdirs() }
        File(dir, "crash_detected_1.txt").writeText("process died")
        val v = DeathEvidence.ofExit(ctx, start)
        assertTrue("the watchdog saw the process die: ${v.detail}", v.crashed)
    }

    @Test
    fun `the exit history reason is used when it belongs to the session`() {
        // No exit history is available under Robolectric, so this test pins
        // the rule that the pure decision applies: a crash reason is a crash.
        val v = DeathEvidence.decideExit(
            osReason = ApplicationExitInfo.REASON_CRASH,
            osAt = System.currentTimeMillis(),
            javaCrashAt = null,
            watchdogAt = null,
            sessionStart = System.currentTimeMillis() - 1_000,
        )
        assertTrue(v.crashed)
    }
}
