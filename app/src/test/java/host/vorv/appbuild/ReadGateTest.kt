package host.vorv.appbuild

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Read before change, at the one place a byte reaches the disk.
 *
 * His rule: Vorv must read existing code and say what it does before it changes
 * it. A rule in a prompt is not a rule; the writer enforces it, so a change with
 * no prior read FAILS and the file is left exactly as it was.
 */
class ReadGateTest {

    private fun project(): File = Files.createTempDirectory("read-gate").toFile()

    @Test
    fun `a change to an existing file this job did not make is refused until it is read`() {
        val root = project()
        val old = File(root, "Old.kt").apply { writeText("// the old launcher\n") }
        val ledger = ReadLedger()

        val refused = JobWriter.write(root, "Old.kt", "// changed\n", ledger, madeInThisJob = false)
        assertTrue("the write must be refused: $refused", refused is JobWriter.Result.Refused)
        assertEquals("the file must be untouched", "// the old launcher\n", old.readText())

        ledger.read("Old.kt", "the launcher activity the owner wrote earlier")
        val allowed = JobWriter.write(root, "Old.kt", "// changed\n", ledger, madeInThisJob = false)
        assertEquals("after the read the change must be allowed", JobWriter.Result.Ok, allowed)
        assertEquals("// changed\n", old.readText())
    }

    @Test
    fun `the refusal names the file and says it must be read first`() {
        val root = project()
        File(root, "Old.kt").writeText("old\n")
        val result = JobWriter.write(root, "Old.kt", "new\n", ReadLedger(), madeInThisJob = false)
        val reason = (result as? JobWriter.Result.Refused)?.reason.orEmpty()
        assertTrue("the refusal must name the file: '$reason'", reason.contains("Old.kt"))
        assertTrue("the refusal must say read: '$reason'", reason.contains("read"))
    }

    @Test
    fun `a file this job made needs no read`() {
        val root = project()
        File(root, "made.kt").writeText("old\n")
        val result = JobWriter.write(root, "made.kt", "new\n", ReadLedger(), madeInThisJob = true)
        assertEquals(JobWriter.Result.Ok, result)
        assertEquals("new\n", File(root, "made.kt").readText())
    }

    @Test
    fun `a new file needs no read`() {
        val root = project()
        val result = JobWriter.write(root, "res/values/new.xml", "<resources/>\n", ReadLedger(), false)
        assertEquals(JobWriter.Result.Ok, result)
        assertTrue(File(root, "res/values/new.xml").isFile)
    }

    @Test
    fun `the ledger knows which files it has stated`() {
        val ledger = ReadLedger()
        ledger.read("Main.kt", "the launcher")
        assertTrue(ledger.mayChange("Main.kt", madeInThisJob = false))
        assertTrue(!ledger.mayChange("Other.kt", madeInThisJob = false))
        assertTrue(ledger.line().contains("Main.kt — the launcher"))
    }
}
