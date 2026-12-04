package host.vorv.watchdog

import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * #177: a death token that is a local is collected, its binder node released,
 * and the watchdog announces a death for a live process.
 *
 * This pins the half that can be checked without a real IPC round trip: what
 * goes into the register transaction is the holder's own field, not a fresh
 * Binder created for the call. MainActivity keeps one holder in a field, so
 * the node now lives as long as the activity.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class WatchdogDeathTokenTest {

    @Test
    fun `the token sent to the watchdog is the one the holder retains`() {
        val holder = WatchdogDeathToken()
        var sent: android.os.IBinder? = null

        holder.register { sent = it }

        assertSame(
            "the registered token must be the holder's field, or nothing keeps its binder node alive",
            holder.binder,
            sent,
        )
    }
}
