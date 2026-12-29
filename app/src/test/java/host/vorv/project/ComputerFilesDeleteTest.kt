package host.vorv.project

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The delete on Vorv's own computer.
 *
 * These tests build a real root file system on disk and delete from it. Each
 * one states the claim it covers — a green suite is only evidence for the
 * claims it actually exercises.
 */
class ComputerFilesDeleteTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var rootfs: File
    private lateinit var home: File
    private lateinit var projects: File
    private lateinit var files: ComputerFiles

    private fun setUpComputer() {
        rootfs = File(tmp.root, "linux/rootfs")
        File(rootfs, "etc").mkdirs()
        home = File(rootfs.parentFile, "home").apply { mkdirs() }
        projects = File(tmp.root, "computer/projects").apply { mkdirs() }
        files = ComputerFiles(rootfs, home, projects)
    }

    @Test
    fun `a file is deleted and really gone`() {
        setUpComputer()
        File(home, "todo.md").writeText("x")

        val outcome = files.deleteOutcome("/root/todo.md", recursive = false)

        assertTrue("a file must delete: $outcome", outcome is ComputerFiles.DeleteOutcome.Deleted)
        outcome as ComputerFiles.DeleteOutcome.Deleted
        assertEquals(1, outcome.files)
        assertEquals(0, outcome.dirs)
        assertFalse("the file must really be gone", File(home, "todo.md").exists())
    }

    @Test
    fun `a folder is refused without recursive and kept whole`() {
        setUpComputer()
        val dir = File(home, "wifi-scanner/src").apply { mkdirs() }
        File(dir, "WifiScanner.java").writeText("class WifiScanner {}")

        val outcome = files.deleteOutcome("/root/wifi-scanner", recursive = false)

        assertTrue("a folder must need recursive: $outcome", outcome is ComputerFiles.DeleteOutcome.Refused)
        assertTrue(
            "the refusal must say how to do it",
            (outcome as ComputerFiles.DeleteOutcome.Refused).reason.contains("recursive=true"),
        )
        assertTrue("the folder must still be there", File(home, "wifi-scanner").exists())
        assertTrue("its contents must still be there", File(dir, "WifiScanner.java").exists())
    }

    @Test
    fun `a folder with recursive is removed with everything inside it`() {
        setUpComputer()
        val dir = File(home, "wifi-scanner/src").apply { mkdirs() }
        File(dir, "WifiScanner.java").writeText("class WifiScanner {}")
        File(home, "wifi-scanner/readme.md").writeText("hi")

        val outcome = files.deleteOutcome("/root/wifi-scanner", recursive = true)

        assertTrue("the folder must delete: $outcome", outcome is ComputerFiles.DeleteOutcome.Deleted)
        outcome as ComputerFiles.DeleteOutcome.Deleted
        assertEquals("two files went", 2, outcome.files)
        assertEquals("two folders went", 2, outcome.dirs)
        assertFalse("the folder must be gone", File(home, "wifi-scanner").exists())
    }

    @Test
    fun `the computer root is never deleted`() {
        setUpComputer()

        val outcome = files.deleteOutcome("/", recursive = true)

        assertTrue("the root must be refused: $outcome", outcome is ComputerFiles.DeleteOutcome.Refused)
        assertTrue(rootfs.exists())
    }

    @Test
    fun `the guest home itself is never deleted`() {
        setUpComputer()
        File(home, "keep.md").writeText("keep")

        val outcome = files.deleteOutcome("/root", recursive = true)

        assertTrue("the home must be refused: $outcome", outcome is ComputerFiles.DeleteOutcome.Refused)
        assertTrue("the home must still be there", home.exists())
        assertTrue("its files must still be there", File(home, "keep.md").exists())
    }

    @Test
    fun `a path that climbs out of the computer is refused`() {
        setUpComputer()
        val outside = File(tmp.root, "outside.txt")
        outside.writeText("secret")

        val outcome = files.deleteOutcome("/root/../../outside.txt", recursive = false)

        assertTrue("an escape must not delete: $outcome", outcome is ComputerFiles.DeleteOutcome.NotFound)
        assertTrue("the file outside must survive", outside.exists())
    }

    @Test
    fun `a path that is not there is reported as not found`() {
        setUpComputer()

        val outcome = files.deleteOutcome("/root/nothing-here.md", recursive = false)

        assertTrue("a missing path must not be a deletion: $outcome", outcome is ComputerFiles.DeleteOutcome.NotFound)
    }

    @Test
    fun `a symlink out of the computer is deleted as a link and its target survives`() {
        setUpComputer()
        val outsideDir = File(tmp.root, "outside").apply { mkdirs() }
        File(outsideDir, "keep.txt").writeText("keep")
        val link = File(home, "link")
        try {
            java.nio.file.Files.createSymbolicLink(link.toPath(), outsideDir.toPath())
        } catch (e: Exception) {
            // A filesystem without symlinks cannot prove this claim.
            return
        }

        val outcome = files.deleteOutcome("/root/link", recursive = true)

        assertTrue("the link must go: $outcome", outcome is ComputerFiles.DeleteOutcome.Deleted)
        assertFalse("the link must be gone", link.exists())
        assertTrue("what the link pointed at must survive", File(outsideDir, "keep.txt").exists())
    }
}
