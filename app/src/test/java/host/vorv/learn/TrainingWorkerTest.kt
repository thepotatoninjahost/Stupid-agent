package host.vorv.learn

import android.app.Application
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import androidx.work.ForegroundInfo
import androidx.work.testing.TestListenableWorkerBuilder
import host.vorv.data.dao.TrainingRunDao
import host.vorv.data.entity.TrainingRunEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.coroutines.Continuation

/**
 * Code review findings 151 and 152.
 *
 * 151: `doWork` reaches `recordPaused` from a coroutine the system has already
 * cancelled, and every Room suspend call checks the caller's job on entry
 * (Kotlin: "When a coroutine is canceled ... the suspending function checks
 * whether it has been canceled. If it has, the coroutine stops and throws
 * CancellationException"). The paused row was therefore never written and the
 * run stayed "running" until the next run relabelled it failed.
 *
 * 152: `notify` built every notification with `setOngoing(true)`, including the
 * final promoted/failed one. Android: "Ongoing notifications do not have an 'X'
 * close button, and are not affected by the 'Clear all' button."
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TrainingWorkerTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()

    private fun worker(): TrainingWorker =
        TestListenableWorkerBuilder<TrainingWorker>(context).build()

    /**
     * Behaves like Room at the one point that matters here: a suspend DAO call
     * checks the caller's job before it writes. A fake that skipped that check
     * could never reproduce the bug.
     */
    private class RecordingRunDao : TrainingRunDao {
        val states = mutableListOf<String>()

        override suspend fun insert(run: TrainingRunEntity): Long = error("not part of this path")

        override suspend fun finish(
            id: Long,
            state: String,
            finishedAt: Long,
            generation: Int,
            steps: Int,
            trainLoss: Double?,
            valLoss: Double?,
            seconds: Double?,
            message: String,
            decision: String,
            corpusRows: Int,
        ) {
            currentCoroutineContext().ensureActive()
            states += state
        }

        override suspend fun recent(limit: Int): List<TrainingRunEntity> = error("not part of this path")

        override fun observeRecent(limit: Int) = error("not part of this path")

        override fun updateProgress(id: Long, message: String, seconds: Double?) = Unit

        override suspend fun runningCount(): Int = error("not part of this path")

        override suspend fun failStale(now: Long, why: String) = error("not part of this path")

        override suspend fun clearAll() = error("not part of this path")
    }

    /**
     * Calls the private suspend `recordPaused` through the same path `doWork`
     * uses, with the coroutine already cancelled.
     */
    private suspend fun callRecordPaused(dao: TrainingRunDao, runId: Long, rows: Int) {
        val method = TrainingWorker::class.java.getDeclaredMethod(
            "recordPaused",
            TrainingRunDao::class.java,
            java.lang.Long.TYPE,
            Integer.TYPE,
            Continuation::class.java,
        )
        method.isAccessible = true
        suspendCancellableCoroutine<Unit> { cont ->
            method.invoke(worker(), dao, runId, rows, cont)
        }
    }

    @Test
    fun `a cancelled run still records its paused row`() {
        val dao = RecordingRunDao()
        runBlocking {
            // Unconfined so the cleanup's own context switch runs inline: the
            // test has to observe what the cancelled coroutine actually wrote,
            // not race a task that was only queued.
            val job = launch(kotlinx.coroutines.Dispatchers.Unconfined) {
                try {
                    awaitCancellation()
                } finally {
                    // The system cancelled us; this is exactly where doWork lands.
                    try {
                        callRecordPaused(dao, 7L, 4)
                    } catch (c: CancellationException) {
                        // Expected: the caller's job is cancelled. What matters is
                        // whether the row was written before the cancellation won.
                    }
                }
            }
            withTimeout(10_000) { job.cancelAndJoin() }
        }
        assertEquals(
            "a run the system stopped must not be left looking like it is still running",
            listOf("paused"),
            dao.states,
        )
    }

    @Test
    fun `a finished run's notification can be dismissed, the running one cannot`() {
        shadowOf(context).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val w = worker()

        val notify = TrainingWorker::class.java.getDeclaredMethod(
            "notify", String::class.java, String::class.java,
        )
        notify.isAccessible = true
        notify.invoke(w, "Training failed", "The run stopped.")

        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val shown = shadowOf(nm).allNotifications
        assertEquals("the final notification must actually be posted", 1, shown.size)
        assertFalse(
            "a finished run's notification is left ongoing, so the owner cannot swipe it away",
            NotificationCompat.getOngoing(shown.single()),
        )

        val foregroundInfo = TrainingWorker::class.java.getDeclaredMethod(
            "foregroundInfo", String::class.java,
        )
        foregroundInfo.isAccessible = true
        val info = foregroundInfo.invoke(w, "Training") as ForegroundInfo
        assertTrue(
            "the progress notification must stay ongoing while the run is live",
            NotificationCompat.getOngoing(info.notification),
        )
    }

    @Test
    fun `the foreground notification channel exists before WorkManager starts it`() {
        // 0.9.54 real screen: tapping "Train now" started TrainingWorker as a
        // foreground job before notify() ever ran. The system rejected the
        // notification (No Channel found for vorv_training), killed the process
        // with CannotPostForegroundServiceNotificationException, and the app
        // vanished to the launcher.
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        assertTrue("test must start with no channel", nm.getNotificationChannel(TrainingWorker.CHANNEL_ID) == null)
        val foregroundInfo = TrainingWorker::class.java.getDeclaredMethod(
            "foregroundInfo", String::class.java,
        )
        foregroundInfo.isAccessible = true
        foregroundInfo.invoke(worker(), "Preparing generation")
        assertTrue(
            "the channel must be created before setForeground uses the notification",
            nm.getNotificationChannel(TrainingWorker.CHANNEL_ID) != null,
        )
    }
}
