package host.vorv.tools

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * #189: a successful install left the downloaded APK in `cache/selfupdate`.
 * It is now purged on a later start, but only once it is old enough that the
 * system installer cannot still be reading it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class SelfUpdateCacheTest {

    private val app: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun `only old apks are purged`() {
        val dir = File(app.cacheDir, "selfupdate").apply { mkdirs() }
        val old = File(dir, "old.apk").apply {
            writeText("apk")
            setLastModified(1_000_000L)
        }
        val fresh = File(dir, "fresh.apk").apply {
            writeText("apk")
            setLastModified(9_999_500L)
        }
        val unrelated = File(dir, "notes.txt").apply {
            writeText("keep")
            setLastModified(1_000_000L)
        }

        val removed = purgeStaleApks(app, nowMs = 10_000_000L, maxAgeMs = 1_000L)

        assertEquals(1, removed)
        assertFalse("the old download must be gone", old.exists())
        assertTrue("an installer may still be reading the fresh one", fresh.exists())
        assertTrue("unrelated files are not ours to delete", unrelated.exists())
    }
}
