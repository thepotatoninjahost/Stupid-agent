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
        relaunchHistory().clear()
    }

    @Test
    fun `a crash report that cannot be written does not stop notify and relaunch`() {
        val reportPath = File(context.getExternalFilesDir(null), "watchdog")
        reportPath.deleteRecursively()
        assertTrue("fixture: the report directory is a regular file", reportPath.createNewFile())

        val controller = Robolectric.buildService(WatchdogService::class.java).create()
        val service = controller.get()

        invokeDeath(service, "binder death")

        assertTrue(
            "the owner is still told the app stopped",
            notifications(service).isNotEmpty(),
        )
        assertNotNull(
            "and the relaunch still happens",
            shadowOf(service).nextStartedActivity,
        )
        controller.destroy()
    }

    @Test
    fun `the crash the breaker will not relaunch is still announced`() {
        relaunchHistory().apply { repeat(5) { addLast(System.currentTimeMillis()) } }

        val controller = Robolectric.buildService(WatchdogService::class.java).create()
        val service = controller.get()

        invokeDeath(service, "binder death")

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

    /** The breaker's shared history, so each test starts from a known state. */
    private fun relaunchHistory(): java.util.ArrayDeque<Long> {
        val field = WatchdogService::class.java
            .getDeclaredField("relaunchTimestamps")
            .apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        return field.get(null) as java.util.ArrayDeque<Long>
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
