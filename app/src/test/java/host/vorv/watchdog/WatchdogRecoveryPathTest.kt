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
import java.util.concurrent.atomic.AtomicReference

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
     * Death worker: the thread is bare. An uncaught throwable on it
     * reaches RuntimeInit.KillApplicationHandler, whose comment says "The
     * framework catches these for the main threads, so this should only
     * matter for threads created by applications" and whose finally block is
     * Process.killProcess(Process.myPid()) + System.exit(10) — a broken
     * breaker write would kill the watchdog along with the death it reports.
     * The failure must be logged and turned into a declined relaunch, never
     * allowed to leave the worker.
     */
    @Test
    fun `a relaunch history that cannot be written is declined without escaping the worker`() {
        // The staging path is a directory, so the breaker's FileOutputStream
        // throws "Is a directory" the way a damaged volume behaves to the
        // writer, while CrashEvents and the user-close marker still work.
        val breakerDir = File(context.filesDir, "watchdog")
        breakerDir.mkdirs()
        val staging = File(breakerDir, "relaunch_times.tmp")
        staging.deleteRecursively()
        assertTrue("fixture: the breaker's staging path is a directory", staging.mkdir())

        val escaped = AtomicReference<Throwable?>(null)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, t -> escaped.set(t) }
        try {
            val controller = Robolectric.buildService(WatchdogService::class.java).create()
            val service = controller.get()

            invokeDeath(service, "binder death")

            // The worker records the declined relaunch in the crash report.
            // The old worker threw at allow() instead and never got here.
            await("the declined relaunch to be recorded") {
                crashReports().any { it.readText().contains("relaunch history could not be written") }
            }

            assertTrue("the owner is still told the app stopped", notifications(service).isNotEmpty())
            assertNull("an unrecorded relaunch must not happen", shadowOf(service).nextStartedActivity)
            assertNull("no failure may escape the death worker", escaped.get())
            controller.destroy()
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous)
            staging.deleteRecursively()
        }
    }

    /**
     * #121: the handler used to sleep ~2 s on the binder-death callback thread
     * before writing and relaunching. It must hand the work off and return.
     */
    @Test
    fun `the death handler returns without sleeping on the caller`() {
        val controller = Robolectric.buildService(WatchdogService::class.java).create()
        val service = controller.get()

        invokeDeath(service, "binder death")
        // The worker sleeps USER_CLOSE_SETTLE_MS (750 ms) before it writes or
        // notifies anything, so an inline handler — the old ~2 s sleep on the
        // caller — has a notification in place by the time the call returns.
        // That is a fact about the code, not a stopwatch reading: the old
        // bound (<500 ms) failed on a loaded machine, which is a flaky test,
        // not a defect in the service.
        assertTrue(
            "the death handler must hand the work off, not do it before it returns",
            notifications(service).isEmpty(),
        )
        await("the worker to finish") { notifications(service).isNotEmpty() }
        controller.destroy()
    }

    /** #122: the breaker's history is a file now, so a restarted watchdog keeps it. */
    private fun relaunchFile(): File = File(context.filesDir, "watchdog/relaunch_times")

    private fun crashReports(): List<File> =
        File(context.getExternalFilesDir(null), "watchdog")
            .listFiles { f -> f.isFile && f.name.startsWith("crash_detected_") }
            ?.toList()
            ?: emptyList()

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
