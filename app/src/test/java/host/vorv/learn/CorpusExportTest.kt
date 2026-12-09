package host.vorv.learn

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CorpusExportTest {

    private val context: Application get() = ApplicationProvider.getApplicationContext()

    @Test
    fun `a written export is a real file with the rows in it`() {
        val jsonl = """{"kind":"CHAT_ASSISTANT","input":"q","output":"a","weight":0.6}"""
        val result = CorpusExport.write(context, jsonl, rows = 1)
        assertTrue(result.message, result.ok)
        val file = result.file
        assertNotNull(file)
        assertEquals(jsonl, file!!.readText())
        assertTrue(result.message.contains("ledger-"))
    }

    @Test
    fun `two exports never overwrite each other`() {
        val first = CorpusExport.write(context, "{\"a\":1}", 1, now = 1_700_000_000_000)
        val second = CorpusExport.write(context, "{\"a\":2}", 1, now = 1_700_000_060_000)
        assertNotEqualsFile(first.file, second.file)
        assertEquals("{\"a\":1}", first.file!!.readText())
    }

    @Test
    fun `two exports in the same second get different names`() {
        // A-134: the old name had one-second resolution, so this is the case
        // that silently replaced the first file.
        val now = 1_700_000_123_456
        val first = CorpusExport.write(context, "{\"a\":1}", 1, now = now)
        val second = CorpusExport.write(context, "{\"a\":2}", 1, now = now)
        assertNotEqualsFile(first.file, second.file)
        assertEquals("{\"a\":1}", first.file!!.readText())
        assertEquals("{\"a\":2}", second.file!!.readText())
    }

    @Test
    fun `an empty export is not written at all`() {
        val result = CorpusExport.write(context, "", rows = 0)
        assertFalse(result.ok)
        assertTrue(result.message.contains("empty"))
        assertTrue(result.file == null || !result.file.exists())
    }

    /** A-262: a GPU bundle names an export; this is the checkable set. */
    @Test
    fun `every export's exact bytes have a fingerprint`() {
        val text = "{\"kind\":\"CHAT_ASSISTANT\",\"input\":\"q\",\"output\":\"a\"}"
        val file = File(CorpusExport.folder(context), "ledger-fingerprint.jsonl")
        file.writeText(text)
        val expected = java.security.MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray())
            .joinToString("") { "%02x".format(it) }

        assertTrue(
            "the export's own hash must be in the set the GPU import checks",
            CorpusExport.fingerprints(CorpusExport.folder(context)).contains(expected),
        )
    }

    /** A-262: a real export can be megabytes; the digest must be its raw bytes. */
    @Test
    fun `a multi-megabyte export gets its raw-byte fingerprint`() {
        val file = File(CorpusExport.folder(context), "ledger-large.jsonl")
        val block = ByteArray(64 * 1024) { (it * 31).toByte() }
        file.outputStream().use { out -> repeat(32) { out.write(block) } }
        val expected = java.security.MessageDigest.getInstance("SHA-256")
            .digest(file.readBytes())
            .joinToString("") { "%02x".format(it) }

        assertTrue(
            "a multi-megabyte export must hash to its exact bytes",
            CorpusExport.fingerprints(CorpusExport.folder(context)).contains(expected),
        )
    }

    @Test
    fun `the folder lives inside the app, not on a shared shelf`() {
        val folder = CorpusExport.folder(context)
        assertTrue(folder.path.startsWith(context.filesDir.path))
        assertTrue(folder.isDirectory || folder.mkdirs())
    }

    @Test
    fun `the share sheet points at our own provider authority`() {
        val result = CorpusExport.write(context, "{\"a\":1}", 1)
        val intent = CorpusExport.shareIntent(context, result.file!!)
        assertNotNull("a written file must be shareable", intent)
        val send = intent!!.getParcelableExtra<android.content.Intent>(android.content.Intent.EXTRA_INTENT)
            ?: intent
        assertEquals("application/json", send.type)
        // A-135: the authority lives in EXTRA_STREAM, which the old case never
        // read; a chooser carrying another provider's URI passed.
        val stream: android.net.Uri? = send.getParcelableExtra(android.content.Intent.EXTRA_STREAM)
        assertNotNull("the share must carry the file URI", stream)
        assertEquals(
            "${context.packageName}.fileprovider",
            stream!!.authority,
        )
        assertTrue(
            "the URI must name the exported file",
            stream.path!!.endsWith(result.file!!.name),
        )
    }

    @Test
    fun `an unreadable path produces a sentence, not a crash`() {
        val blocked = File(context.filesDir, CorpusExport.FOLDER)
        if (blocked.exists()) blocked.deleteRecursively()
        blocked.writeText("not a folder")
        val result = CorpusExport.write(context, "{\"a\":1}", 1)
        assertFalse(result.ok)
        assertTrue(result.message.isNotBlank())
        blocked.delete()
    }

    /**
     * The claim: two exports made in the same second are two files. With a
     * one-second name and an in-place write, the second export replaced the
     * first, so the owner's earlier training file vanished without a message.
     */
    @Test
    fun `two exports in the same second are both kept`() {
        val now = 1_700_000_123_000
        val first = CorpusExport.write(context, "{\"a\":1}", 1, now = now)
        val second = CorpusExport.write(context, "{\"a\":2}", 1, now = now)
        assertTrue(first.message, first.ok)
        assertTrue(second.message, second.ok)
        assertNotEqualsFile(first.file, second.file)
        assertEquals("{\"a\":1}", first.file!!.readText())
        assertEquals("{\"a\":2}", second.file!!.readText())
    }

    /**
     * The claim: an export is replaced by one rename, so a reader that opened
     * the previous file keeps a whole document. An in-place `writeText` fails
     * this: it truncates the same file the reader is holding.
     */
    @Test
    fun `a replaced export is one file to a reader, old or new`() {
        val target = File(CorpusExport.folder(context), "ledger-atomic-test.jsonl")
        target.writeText("{\"old\":1}")
        val before = target.inputStream()
        try {
            val result = CorpusExport.writeInto(target, "{\"new\":2}", rows = 1)
            assertTrue(result.message, result.ok)
            assertEquals("{\"old\":1}", before.bufferedReader().readText())
        } finally {
            before.close()
        }
        assertEquals("{\"new\":2}", target.readText())
    }

    private fun assertNotEqualsFile(a: File?, b: File?) {
        assertNotNull(a)
        assertNotNull(b)
        assertTrue("exports collided: ${a!!.name}", a.name != b!!.name)
    }
}
