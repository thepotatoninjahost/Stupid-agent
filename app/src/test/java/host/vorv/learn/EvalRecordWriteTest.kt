package host.vorv.learn

import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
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

    @Test
    fun `content that survived exactly is accepted`() {
        val file = tmp.newFile("eval.json")
        val body = "{\"suiteVersion\":2,\"valLoss\":0.5}"
        file.writeText(body)
        Trainer(tmp.newFolder("brain2")).requireTextOnDisk(file, body, "eval record")
    }
}
