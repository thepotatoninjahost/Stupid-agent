package host.vorv

import android.app.Application
import android.view.View
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Code review finding 181: `BootTracer.complete` ran as soon as `setContent`
 * returned. `setContent` only schedules the first composition, so a crash in
 * the first frames was recorded as a completed boot and the crash counter —
 * the input to safe mode — was deleted anyway.
 *
 * The contract pinned here: installing the first-frame hook writes nothing;
 * the BOOT_COMPLETE marker appears only when the first pre-draw runs. At
 * 1a27168 there is no first-frame hook to call, so the old-code proof is
 * recorded in the review as a documented exception; the timing itself is what
 * this test exercises.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BootTracerFirstFrameTest {

    @Test
    fun `a boot completes on the first pre-draw, not when the hook is installed`() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        BootTracer.start(ctx)
        val view = View(ctx)

        BootTracer.completeOnFirstFrame(view)
        assertFalse(
            "the hook must not mark the boot complete before a frame is drawn",
            BootTracer.readTrace(ctx).contains("BOOT_COMPLETE"),
        )

        view.viewTreeObserver.dispatchOnPreDraw()
        assertTrue(
            "the first pre-draw is the moment the first frame is really up",
            BootTracer.readTrace(ctx).contains("BOOT_COMPLETE"),
        )
    }
}
