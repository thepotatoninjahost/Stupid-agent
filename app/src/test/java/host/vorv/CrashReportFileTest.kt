package host.vorv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * #184: the synchronous crash report is the one artifact that must survive the
 * dying process, and `writeText` never flushes it. The claim covered here is
 * narrow and exact: the writer syncs the file descriptor before returning, and
 * the whole report is on disk. Whether a given device's kernel honours the
 * sync through a power loss is not observable from a JVM unit test.
 */
class CrashReportFileTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `the report is written whole and synced before the writer returns`() {
        val file = File(tmp.root, "crash_java_1_pid2.txt")
        val text = "java.lang.IllegalStateException: boom\n\tat host.vorv.X.y(X.kt:1)\n"
        var synced = false
        writeCrashReportFile(file, text, sync = { synced = true })
        assertEquals(text, file.readText())
        assertTrue("the report must be synced before the handler returns", synced)
    }
}
