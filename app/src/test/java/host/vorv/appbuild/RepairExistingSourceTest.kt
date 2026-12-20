package host.vorv.appbuild

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Order 9: a compile error in a source that the current plan did not write
 * (an earlier plan's activity, or the owner's own file) must still name that
 * file. Before this, the repair step only looked at model and scaffold files,
 * saw no name, and stopped with "no file I wrote was named".
 */
class RepairExistingSourceTest {

    @Test
    fun `a compile error in an older project source is named for repair`() {
        val root = Files.createTempDirectory("repair-existing").toFile()
        val old = File(root, "ReportActivity.kt")
        old.writeText("package host.vorv.app\nclass ReportActivity\n")
        File(root, "res/layout").mkdirs()
        val files = AppJob.kotlinSources(root)
        assertEquals(listOf("ReportActivity.kt"), files)

        val output = "/data/user/0/host.vorv/files/computer/projects/x/ReportActivity.kt:19:70: " +
            "error: unresolved reference 'report_title'."
        val diagnostic = CompileError.first(output, files)
        assertNotNull("the older source must be found by its file name", diagnostic)
        assertEquals("ReportActivity.kt", diagnostic?.name)
        assertEquals(19, diagnostic?.line)
    }
}
