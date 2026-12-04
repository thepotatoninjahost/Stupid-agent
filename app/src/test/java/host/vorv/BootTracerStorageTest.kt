package host.vorv

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * #183/A-2: external storage can be unmounted, and `getExternalFilesDir` then
 * returns null. `File(null, name)` is a relative path at the process working
 * directory, so every diagnostic write failed inside `runCatching` and the
 * "previous boot" check had no file to read — the diagnostics the class exists
 * to preserve were exactly what was lost.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class BootTracerStorageTest {

    private val app: Context get() = ApplicationProvider.getApplicationContext()

    /** The state the phone reaches when external storage is not mounted. */
    private class NoExternal(context: Context) : ContextWrapper(context) {
        override fun getExternalFilesDir(type: String?): File? = null
    }

    @Test
    fun `without external storage the trace is written inside the app`() {
        val ctx = NoExternal(app)
        assertEquals(File(ctx.filesDir, "boot_trace.txt"), BootTracer.traceFile(ctx))
        BootTracer.step(ctx, "probe_step")
        val trace = BootTracer.traceFile(ctx).readText()
        assertTrue("the breadcrumb must reach a real file", trace.contains("probe_step"))
    }

    @Test
    fun `without external storage the crash counter is readable and writable`() {
        val ctx = NoExternal(app)
        assertEquals(File(ctx.filesDir, "crash_count.txt"), BootTracer.crashCountFile(ctx))
        assertEquals(1, BootTracer.incrementCrashCount(ctx))
        assertEquals(1, BootTracer.getCrashCount(ctx))
    }
}
