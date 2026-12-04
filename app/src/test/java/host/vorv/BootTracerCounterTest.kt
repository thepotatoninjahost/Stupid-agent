package host.vorv

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * #186: the crash counter was rewritten in place with writeText. A kill
 * mid-write leaves a torn file, getCrashCount then reads 0, and safe mode is
 * never reached however many times the app has crashed.
 *
 * The claim covered here: the counter is replaced by one rename, so a reader
 * that opened the old value keeps it — a torn counter cannot be observed and
 * a complete one always is.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BootTracerCounterTest {

    @Test
    fun `the crash counter is replaced in one rename, never torn`() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val file = BootTracer.crashCountFile(ctx)
        file.parentFile?.mkdirs()
        file.writeText("1")
        val before = file.inputStream()
        try {
            assertEquals(2, BootTracer.incrementCrashCount(ctx))
            assertEquals("1", before.bufferedReader().readText())
        } finally {
            before.close()
        }
        assertEquals("2", file.readText())
        assertEquals(2, BootTracer.getCrashCount(ctx))
    }
}
