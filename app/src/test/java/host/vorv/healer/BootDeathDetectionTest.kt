package host.vorv.healer

import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/**
 * The boot decision, tested end to end against a fake device filesystem.
 *
 * This is the exact rule the app now runs at every launch: the evidence is
 * read UNCONDITIONALLY and decides whether the previous session crashed.
 *
 * The bug (2026-12-29): the evidence was only read when the previous boot
 * trace did not end with BOOT_COMPLETE — and BOOT_COMPLETE is written when
 * the FIRST FRAME is drawn. A crash that happened later, while a task was
 * running, left a boot trace that looked finished, so the crash was never
 * seen, never counted, and never reported.
 */
@RunWith(RobolectricTestRunner::class)
class BootDeathDetectionTest {

    private val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()

    private fun crashLogDir(): File =
        File(ctx.getExternalFilesDir(null), "crash_logs").apply { mkdirs() }

    @Before
    fun clear() {
        crashLogDir().listFiles()?.forEach { it.delete() }
        File(ctx.getExternalFilesDir(null), "watchdog").listFiles()?.forEach { it.delete() }
    }

    @Test
    fun `a crash after the window was up is still detected`() {
        val start = System.currentTimeMillis() - 1_000
        File(crashLogDir(), "crash_real.txt").writeText("java.lang.IllegalStateException: boom")

        // previousBootFinished = true is the case the old gate threw away: the
        // crash happened after the first frame, so the trace looked finished.
        val plan = BootDeathDetection.detect(ctx, start, previousBootFinished = true)

        assertTrue("a crash after the first frame must be a crash: ${plan.line}", plan.crashed)
        assertNotNull("the facts must exist", plan.facts)
        assertTrue(plan.facts!!.previousSessionCrashed)
        assertNotNull("a crash must have a line for the owner", plan.line)
    }

    @Test
    fun `an ordinary launch reports nothing`() {
        val plan = BootDeathDetection.detect(
            ctx,
            System.currentTimeMillis() - 1_000,
            previousBootFinished = true,
        )
        assertFalse(plan.crashed)
        assertNull("an ordinary launch must have no verdict line", plan.line)
        assertNull("an ordinary launch must have no crash facts", plan.facts)
    }

    @Test
    fun `an unfinished boot with no evidence says so and claims no crash`() {
        val plan = BootDeathDetection.detect(
            ctx,
            System.currentTimeMillis() - 1_000,
            previousBootFinished = false,
        )
        assertFalse(plan.crashed)
        assertNotNull("an unfinished boot must be mentioned", plan.line)
        assertTrue(
            "the line must say nothing proves a crash: ${plan.line}",
            plan.line!!.contains("nothing says it crashed"),
        )
        assertNull("no crash facts for an ordinary end", plan.facts?.takeIf { it.hasSomethingToReport })
    }

    @Test
    fun `a crash report from an earlier session proves nothing`() {
        val plan = BootDeathDetection.detect(
            ctx,
            System.currentTimeMillis() + 60_000,
            previousBootFinished = true,
        )
        assertFalse("last week's crash is not this session's crash", plan.crashed)
        assertNull(plan.facts)
    }
}
