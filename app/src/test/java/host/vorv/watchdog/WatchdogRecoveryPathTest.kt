package host.vorv.watchdog

import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/**
 * A-92: a crash report that cannot be written must not stop the recovery.
 *
 * getExternalFilesDir returns null while external storage is unmounted (the
 * path then turns CWD-relative) and writeText throws on a full or unwritable
 * volume. The death is already claimed before the report is written, so an
 * exception there used to leave the owner with no crash file, no notification
 * and no relaunch, and the 30 s claim window suppressed redetection.
 *
 * The failing write is produced the way a full volume behaves to the writer —
 * the "watchdog" report directory is a regular file, so mkdirs fails and
 * writeText throws "Not a directory".
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class WatchdogRecoveryPathTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun reset() {
        UserCloseMarker.clear(context)
        CrashEvents.file(context).delete()
        relaunchFile().delete()
    }

    @Test
    fun `a crash report that cannot be written does not stop notify and relaunch`() {
        val reportPath = File(context.getExternalFilesDir(null), "watchdog")
        reportPath.deleteRecursively()
        assertTrue("fixture: the report directory is a regular file", reportPath.createNewFile())

        val controller = Robolectric.buildService(WatchdogService::class.java).create()
        val service = controller.get()

        invokeDeath(service, "binder death")

        // nextStartedActivity CONSUMES the intent, so read it once inside the wait.
        var launched: android.content.Intent? = null
        await("the death to be handled") {
            notifications(service).isNotEmpty()
        }
        await("the relaunch") { shadowOf(service).nextStartedActivity.also { launched = it } != null }
        assertTrue(
            "the owner is still told the app stopped",
            notifications(service).isNotEmpty(),
        )
        assertNotNull("and the relaunch still happens", launched)
        controller.destroy()
    }

    @Test
    fun `the crash the breaker will not relaunch is still announced`() {
        seedRelaunchHistory(5)

        val controller = Robolectric.buildService(WatchdogService::class.java).create()
        val service = controller.get()

        invokeDeath(service, "binder death")

        await("the notification") { notifications(service).isNotEmpty() }
        Thread.sleep(300) // let the worker pass the breaker branch
        assertTrue(
            "the final crash of the window still posts its notification",
            notifications(service).isNotEmpty(),
        )
        assertNull(
            "and the breaker still refuses to relaunch it",
            shadowOf(service).nextStartedActivity,
        )
        controller.destroy()
    }

    /**
     * #121: the handler used to sleep ~2 s on the binder-death callback thread
     * before writing and relaunching. It must hand the work off and return.
     */
    @Test
    fun `the death handler returns without sleeping on the caller`() {
        val controller = Robolectric.buildService(WatchdogService::class.java).create()
        val service = controller.get()

        val started = System.nanoTime()
        invokeDeath(service, "binder death")
        val elapsedMs = (System.nanoTime() - started) / 1_000_000

        assertTrue("the caller waited ${elapsedMs}ms on the death path", elapsedMs < 500)
        await("the worker to finish") { notifications(service).isNotEmpty() }
        controller.destroy()
    }

    /** #122: the breaker's history is a file now, so a restarted watchdog keeps it. */
    private fun relaunchFile(): File = File(context.filesDir, "watchdog/relaunch_times")

    private fun seedRelaunchHistory(count: Int) {
        val file = relaunchFile()
        file.parentFile?.mkdirs()
        val now = System.currentTimeMillis()
        file.writeText((1..count).joinToString("\n") { (now - it).toString() })
    }

    private fun await(what: String, timeoutMs: Long = 6_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) throw AssertionError("timed out waiting for $what")
            Thread.sleep(20)
        }
    }

    private fun invokeDeath(service: WatchdogService, method: String) {
        val died = WatchdogService::class.java
            .getDeclaredMethod("onMainProcessDied", String::class.java)
            .apply { isAccessible = true }
        died.invoke(service, method)
    }

    private fun notifications(service: WatchdogService) =
        shadowOf(service.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .allNotifications
}
