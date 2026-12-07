package host.vorv.selfupdate

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * A-190: `verifyApk` is the only gate between a downloaded file and installing
 * it over Vorv, and it had no test at all. These pin the three refusals that
 * need no second APK: missing, empty, and not-an-APK. The package, downgrade
 * and signer-set refusals need a fixture with a real manifest and signing
 * block; they remain untested here.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SelfUpdateVerifyApkTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()

    @Test
    fun `a missing file is refused before Android is asked`() {
        val missing = File(context.cacheDir, "no-such-update.apk")
        missing.delete()
        val why = SelfUpdate.verifyApk(context, missing)
        assertNotNull(why)
        assertTrue(why!!, why.contains("missing or empty"))
    }

    @Test
    fun `an empty file is refused`() {
        val empty = File(context.cacheDir, "empty-update.apk")
        empty.writeBytes(ByteArray(0))
        val why = SelfUpdate.verifyApk(context, empty)
        assertNotNull(why)
        assertTrue(why!!, why.contains("missing or empty"))
    }

    @Test
    fun `a file Android cannot read as an app is refused`() {
        val bogus = File(context.cacheDir, "bogus-update.apk")
        bogus.writeText("this is not a zip, let alone an APK")
        val why = SelfUpdate.verifyApk(context, bogus)
        assertNotNull("a text file must never be installed as Vorv", why)
        assertTrue(why!!, why.contains("not a valid APK"))
    }
}
