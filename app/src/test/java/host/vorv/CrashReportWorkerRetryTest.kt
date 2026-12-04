package host.vorv

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * #205/A-3: a write failure returned Result.retry() with no attempt cap, so a
 * permanent storage fault kept retrying the same crash report forever. The
 * claim covered here is the worker's own decision — the first failures retry,
 * the fifth run gives up. WorkManager's default backoff (EXPONENTIAL, 30 s)
 * already spaces those retries; it is not this test's subject.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CrashReportWorkerRetryTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    /** A file where `crash_logs/` must be a directory: every report write fails. */
    private fun breakCrashDir() {
        val dir = File(context.getExternalFilesDir(null) ?: context.filesDir, "crash_logs")
        dir.deleteRecursively()
        dir.parentFile?.mkdirs()
        assertTrue("a file must take the directory's place", dir.createNewFile())
    }

    private fun worker(attempt: Int): CrashReportWorker =
        TestListenableWorkerBuilder<CrashReportWorker>(context)
            .setRunAttemptCount(attempt)
            .build()

    @Test
    fun `a permanent write failure is retried, then given up`() {
        breakCrashDir()
        assertEquals(ListenableWorker.Result.retry(), worker(0).doWork())
        assertEquals(ListenableWorker.Result.retry(), worker(CrashReportWorker.MAX_ATTEMPTS - 2).doWork())
        assertEquals(ListenableWorker.Result.failure(), worker(CrashReportWorker.MAX_ATTEMPTS - 1).doWork())
    }
}
