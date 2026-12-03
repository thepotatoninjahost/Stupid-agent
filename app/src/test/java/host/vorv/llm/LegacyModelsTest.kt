package host.vorv.llm

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * #178/A-1: a v0.4.0 install can hold a multi-GB GGUF under `filesDir/models`,
 * and the boot cleanup is a recursive delete of it.
 *
 * The claim this test exercises is the thread the delete runs on — not how
 * fast the delete is. [LegacyModels.remove] must hand the work to a worker
 * thread, because the caller is `MainActivity.onCreate`.
 */
class LegacyModelsTest {

    private fun tempFilesDir(): File =
        File(System.getProperty("java.io.tmpdir"), "legacy-models-${System.nanoTime()}")

    @Test
    fun `the legacy model delete runs on a worker thread`() = runBlocking {
        val filesDir = tempFilesDir()
        val legacy = LegacyModels.dir(filesDir)
        assertTrue(legacy.mkdirs())
        File(legacy, "old-model.gguf").writeBytes(ByteArray(16))

        val caller = Thread.currentThread()
        var worker: Thread? = null
        val removed = LegacyModels.remove(filesDir) { dir ->
            worker = Thread.currentThread()
            dir.deleteRecursively()
        }

        assertTrue("the legacy directory must be gone", removed)
        assertFalse(legacy.exists())
        assertNotNull("the injected delete must actually run", worker)
        assertNotSame("the delete must not run on the caller's thread", caller, worker)
    }

    @Test
    fun `a missing legacy directory needs no delete`() = runBlocking {
        var ran = false
        val removed = LegacyModels.remove(tempFilesDir()) {
            ran = true
            true
        }
        assertTrue(removed)
        assertFalse("nothing to delete means nothing runs", ran)
    }
}
