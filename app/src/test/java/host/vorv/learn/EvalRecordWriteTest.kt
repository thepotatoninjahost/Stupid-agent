package host.vorv.learn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/**
 * #53: `writeText(body); if (!file.exists()) throw` was dead — writeText either
 * creates the file or throws, so the check could never fail. The record is now
 * read back and compared, and this test shows the comparison rejecting a file
 * whose bytes are not the ones that were meant to be written.
 */
class EvalRecordWriteTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `content that did not survive the write is refused`() {
        val file = tmp.newFile("eval.json")
        file.writeText("{\"valLoss\":1.0}") // a truncated/tampered record

        val trainer = Trainer(tmp.newFolder("brain"))
        val thrown = runCatching {
            trainer.requireTextOnDisk(file, "{\"valLoss\":2.0,\"total\":40}", "eval record")
        }.exceptionOrNull()

        assertTrue("a mismatched record must throw, got $thrown", thrown is IOException)
        assertTrue(thrown!!.message!!.contains("eval record"))
        assertTrue(thrown.message!!.contains("did not survive the write"))
    }

    /**
     * A-32: Double.toString writes 4.5E-4 for small losses. The old regex read
     * that back as 4.5, three orders of magnitude too large, which made every
     * later gate easier to pass.
     */
    @Test
    fun `an exponent in a stored loss is read as the number it is`() {
        val brain = tmp.newFolder("brain-exp")
        val dir = WeightsStore.dirFor(brain, 1).apply { mkdirs() }
        File(dir, "eval.json").writeText(
            """{"suiteVersion":${EvalSuite.VERSION},"valLoss": 4.5E-4, "passed": {"INSTRUCTION": 1}, "total": {"INSTRUCTION": 1}}""",
        )

        val report = Trainer(brain).evalRecord(1)
        assertEquals(4.5e-4, report!!.valLoss!!, 1e-12)
    }

    @Test
    fun `content that survived exactly is accepted`() {
        val file = tmp.newFile("eval.json")
        val body = "{\"suiteVersion\":2,\"valLoss\":0.5}"
        file.writeText(body)
        Trainer(tmp.newFolder("brain2")).requireTextOnDisk(file, body, "eval record")
    }
}
