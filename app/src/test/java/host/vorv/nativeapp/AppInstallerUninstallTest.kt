package host.vorv.nativeapp

import android.app.Application
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageInstaller
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowPackageInstaller

/**
 * Code review finding 162.
 *
 * The uninstall result PendingIntent named an action nobody listened for, so
 * `uninstall` returned ok=true ("asked the system") before Android had decided
 * anything, and NativeTestTool recorded the uninstall check as passed even when
 * the owner declined. These tests answer the system's status sender themselves,
 * the way PackageInstaller does, and check that the verdict decides the result.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AppInstallerUninstallTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val pkg = "com.example.todo"

    @org.junit.Before
    fun warmUpPackageInstaller() {
        // The first PackageInstaller use in a JVM is much slower than the rest;
        // paying it here keeps it out of the verdict wait.
        AppInstaller(context)
        context.packageManager.packageInstaller
        Shadow.extract<ShadowPackageInstaller>(context.packageManager.packageInstaller)
    }

    private fun shadowInstaller(): ShadowPackageInstaller =
        Shadow.extract(context.packageManager.packageInstaller)

    private suspend fun statusSender(): IntentSender = withTimeout(60_000) {
        var sender: IntentSender? = null
        while (sender == null) {
            // The paused main looper also has to run: the uninstall call is made
            // from a worker thread, and Robolectric queues work it has to deliver.
            org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()
            sender = shadowInstaller().getLastUninstalledStatusReceiver(pkg)
            if (sender == null) delay(10)
        }
        sender
    }

    private fun answer(sender: IntentSender, status: Int, message: String) {
        sender.sendIntent(
            context,
            0,
            Intent()
                .putExtra(PackageInstaller.EXTRA_STATUS, status)
                .putExtra(PackageInstaller.EXTRA_STATUS_MESSAGE, message),
            null,
            null,
        )
        // The status is a broadcast: it reaches the registered receiver when the
        // main looper runs it, exactly as the system's send would.
        org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `a removal the owner declines is not reported as done`() = runBlocking {
        val installer = AppInstaller(context)
        val result = async(Dispatchers.IO) { installer.uninstall(pkg) }
        val sender = statusSender()

        answer(sender, PackageInstaller.STATUS_FAILURE, "the owner declined")

        val verdict = withTimeout(10_000) { result.await() }
        assertFalse(
            "a removal that did not happen must not be reported as done",
            verdict.ok,
        )
        assertTrue("the system's reason must survive: ${verdict.detail}", verdict.detail.contains("declined"))
    }

    @Test
    fun `a confirmed removal is reported done only after the verdict arrives`() = runBlocking {
        val installer = AppInstaller(context)
        val result = async(Dispatchers.IO) { installer.uninstall(pkg) }
        val sender = statusSender()

        assertFalse(
            "uninstall must wait for the system's verdict, not report success on the request",
            result.isCompleted,
        )

        answer(sender, PackageInstaller.STATUS_SUCCESS, "")

        val verdict = withTimeout(10_000) { result.await() }
        assertTrue("a confirmed removal is done: ${verdict.detail}", verdict.ok)
    }
}
