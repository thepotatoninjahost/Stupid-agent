package host.vorv.tools

import androidx.documentfile.provider.DocumentFile
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.nio.file.Files

/**
 * 84 (code review, 2026-11): `file_write` must not leave a half-written
 * document.
 *
 * SAF has no rename-over-existing primitive, so the new content is written in
 * full to a staging document and swapped in with two renames. These tests use
 * DocumentFile's own `java.io.File`-backed provider, where rename, create and
 * delete are the same operations a SAF provider performs. The
 * ContentResolver stream is the one part not exercised here: in production it
 * writes the staging bytes, and the staging copy is what these tests hold to.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class FileWriteAtomicTest {

    private lateinit var dirFile: File
    private lateinit var dir: DocumentFile

    @Before
    fun setUp() {
        dirFile = Files.createTempDirectory("vorv-atomic-write").toFile()
        dir = DocumentFile.fromFile(dirFile)
    }

    @After
    fun tearDown() {
        dirFile.deleteRecursively()
    }

    /** Write to a document the way the tool's stream lambda does. */
    private fun writeTo(document: DocumentFile, text: String) {
        File(dirFile, document.name ?: error("the document has no name")).writeText(text)
    }

    private fun leftovers(): List<String> =
        dirFile.listFiles().orEmpty().map { it.name }
            .filter { it.contains(ATOMIC_STAGING_SUFFIX) || it.contains(ATOMIC_BACKUP_SUFFIX) }

    @Test
    fun `a write that dies midway leaves the existing document whole`() {
        File(dirFile, "notes.txt").writeText("the original text")

        val result = stageDocumentWrite(dir, "notes.txt", "text/plain") { staging ->
            writeTo(staging, "half of the new")
            throw IOException("disk full")
        }

        assertNull("a failed write must report a failure", result.document)
        assertTrue(
            "the error must say the original was untouched: ${result.error}",
            result.error!!.contains("before 'notes.txt' was touched"),
        )
        assertEquals(
            "the old content must survive a write that never completed",
            "the original text",
            File(dirFile, "notes.txt").readText(),
        )
        assertTrue("no staging or backup copy may be left: ${leftovers()}", leftovers().isEmpty())
    }

    @Test
    fun `a completed overwrite replaces the document and leaves no staging copy`() {
        File(dirFile, "notes.txt").writeText("old content")

        val result = stageDocumentWrite(dir, "notes.txt", "text/plain") { writeTo(it, "new content") }

        assertNotNull("the write must report the document: ${result.error}", result.document)
        assertEquals("new content", File(dirFile, "notes.txt").readText())
        assertEquals("notes.txt", result.document!!.name)
        assertTrue("no staging or backup copy may be left: ${leftovers()}", leftovers().isEmpty())
    }

    @Test
    fun `a new document is staged under a temporary name first`() {
        val result = stageDocumentWrite(dir, "fresh.txt", "text/plain") { writeTo(it, "hello") }

        assertNotNull(result.document)
        assertEquals("hello", File(dirFile, "fresh.txt").readText())
        assertEquals("fresh.txt", result.document!!.name)
        assertTrue("no staging copy may be left: ${leftovers()}", leftovers().isEmpty())
    }

    @Test
    fun `an interrupted swap is repaired on the next write`() {
        // A crash between the two renames leaves the previous content under
        // the backup name and nothing under the real name.
        File(dirFile, "notes.txt$ATOMIC_BACKUP_SUFFIX").writeText("the previous text")
        assertFalse(File(dirFile, "notes.txt").exists())

        val result = stageDocumentWrite(dir, "notes.txt", "text/plain") { writeTo(it, "the next text") }

        assertNotNull("the write must report the document: ${result.error}", result.document)
        assertEquals("the next text", File(dirFile, "notes.txt").readText())
        assertTrue("the repaired backup must be gone: ${leftovers()}", leftovers().isEmpty())
    }

    /**
     * 84: writing in place when rename is unavailable is the old defect with a
     * different trigger — a failed in-place write truncates the user's file.
     * The code must refuse and leave the original untouched.
     */
    @Test
    fun `a provider that cannot rename refuses the overwrite and keeps the original`() {
        File(dirFile, "notes.txt").writeText("the original text")
        // A directory where the backup must go makes the rename fail, which is
        // what a provider without rename support looks like to this code.
        File(dirFile, "notes.txt$ATOMIC_BACKUP_SUFFIX").mkdir()

        val result = stageDocumentWrite(dir, "notes.txt", "text/plain") { writeTo(it, "new text") }

        assertNull("a provider without rename must not report a write", result.document)
        assertTrue(
            "the refusal must name the reason: ${result.error}",
            result.error!!.contains("cannot rename"),
        )
        assertEquals("the original text", File(dirFile, "notes.txt").readText())
        assertFalse(
            "the staging copy must be removed",
            File(dirFile, "notes.txt$ATOMIC_STAGING_SUFFIX").exists(),
        )
    }

    /**
     * 84: a SAF provider may append an extension to a renamed document. The
     * backup then no longer has the exact name the repair looks for, so the
     * repair must find it by prefix instead of losing the old content.
     */
    @Test
    fun `a backup a provider renamed with an extension is still repaired`() {
        File(dirFile, "notes.txt$ATOMIC_BACKUP_SUFFIX.txt").writeText("the previous text")
        assertFalse(File(dirFile, "notes.txt").exists())

        val result = stageDocumentWrite(dir, "notes.txt", "text/plain") { writeTo(it, "the next text") }

        assertNotNull("the write must report the document: ${result.error}", result.document)
        assertEquals("the next text", File(dirFile, "notes.txt").readText())
        assertFalse(
            "the repaired backup must be gone",
            File(dirFile, "notes.txt$ATOMIC_BACKUP_SUFFIX.txt").exists(),
        )
    }
}
