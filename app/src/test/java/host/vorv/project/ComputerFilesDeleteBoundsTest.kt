package host.vorv.project

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 0.9.91: the recursive delete on Vorv's own computer is BOUNDED.
 *
 * The walk used to have no depth limit and no entry limit. A folder with a
 * very deep tree kept the tool running until the kernel's own wall ended it,
 * and the owner was then told the delete "timed out" — which is not what
 * happened, and left the work half done and unexplained.
 *
 * These tests build a real tree on disk and delete from it.
 */
class ComputerFilesDeleteBoundsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var rootfs: File
    private lateinit var home: File
    private lateinit var files: ComputerFiles

    private fun setUpComputer() {
        rootfs = File(tmp.root, "linux/rootfs")
        File(rootfs, "etc").mkdirs()
        home = File(rootfs.parentFile, "home").apply { mkdirs() }
        files = ComputerFiles(rootfs, home, null)
    }

    /**
     * The depth bound: a tree deeper than the budget stops, and the owner is
     * told what happened.
     */
    @Test
    fun `a tree deeper than the bound stops and says so`() {
        setUpComputer()
        val deep = File(home, "deep")
        deep.mkdirs()
        var here = deep
        // The budget is 64 levels; 80 is past it.
        repeat(80) {
            here = File(here, "d").apply { mkdirs() }
        }
        File(here, "leaf.txt").writeText("x")

        val outcome = files.deleteOutcome("/root/deep", recursive = true)

        assertTrue(
            "a tree past the depth bound must be a failure, not a delete: $outcome",
            outcome is ComputerFiles.DeleteOutcome.Failed,
        )
        val why = (outcome as ComputerFiles.DeleteOutcome.Failed).reason
        assertTrue("the reason must name the depth: $why", why.contains("deeper than"))
        assertTrue("the reason must say what to do: $why", why.contains("delete the inner folders first"))
    }

    /**
     * The entry bound: a folder with more entries than the budget stops, and
     * the owner is told what happened.
     */
    @Test
    fun `a folder with more entries than the bound stops and says so`() {
        setUpComputer()
        val many = File(home, "many").apply { mkdirs() }
        // The budget is 20 000 entries; 20 050 is past it.
        repeat(20_050) { i ->
            File(many, "f$i.txt").writeText("x")
        }

        val outcome = files.deleteOutcome("/root/many", recursive = true)

        assertTrue(
            "a folder past the entry bound must be a failure, not a delete: $outcome",
            outcome is ComputerFiles.DeleteOutcome.Failed,
        )
        val why = (outcome as ComputerFiles.DeleteOutcome.Failed).reason
        assertTrue("the reason must name the bound: $why", why.contains("more than"))
        assertTrue("the reason must say what to do: $why", why.contains("delete it in smaller pieces"))
    }

    /**
     * A tree inside the bounds still deletes, and says what it removed.
     */
    @Test
    fun `a tree inside the bounds still deletes`() {
        setUpComputer()
        val dir = File(home, "ok/src").apply { mkdirs() }
        File(dir, "A.java").writeText("class A {}")
        File(home, "ok/readme.md").writeText("hi")

        val outcome = files.deleteOutcome("/root/ok", recursive = true)

        assertTrue("the folder must delete: $outcome", outcome is ComputerFiles.DeleteOutcome.Deleted)
        outcome as ComputerFiles.DeleteOutcome.Deleted
        assertEquals2(2, outcome.files)
        assertEquals2(2, outcome.dirs)
        assertFalse("the folder must be gone", File(home, "ok").exists())
    }

    private fun assertEquals2(expected: Int, actual: Int) =
        org.junit.Assert.assertEquals("counts", expected, actual)
}
