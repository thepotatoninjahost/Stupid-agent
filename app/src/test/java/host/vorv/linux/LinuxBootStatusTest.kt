package host.vorv.linux

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * #172: `refreshLinuxStatus` used to run in the ViewModel constructor, on the
 * main thread, and it opens the APK, lists its assets and stats the rootfs.
 *
 * The claim this test exercises is the thread the read runs on, not what this
 * build happens to contain.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class LinuxBootStatusTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `the Setup card facts are read on a worker thread`() = runBlocking {
        val guest = LinuxSystem(context)

        val caller = Thread.currentThread()
        var worker: Thread? = null
        val status = readLinuxBootStatus(guest) { _ ->
            worker = Thread.currentThread()
            false
        }

        assertFalse("the injected check's answer is the one published", status.toolchainInstalled)
        assertNotNull("the injected toolchain check must actually run", worker)
        assertNotSame("the read must not run on the caller's thread", caller, worker)
    }
}
