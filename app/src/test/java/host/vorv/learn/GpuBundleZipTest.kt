package host.vorv.learn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * The unzip step. It must hash exactly the bytes it wrote, and leave nothing
 * behind when a copy fails — a half model on disk is the failure this test exists
 * to prevent.
 */
class GpuBundleZipTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val payload = ByteArray(4096) { (it * 7).toByte() }

    private fun zip(entries: Map<String, ByteArray>): File {
        val file = tmp.newFile("bundle.zip")
        ZipOutputStream(file.outputStream()).use { out ->
            for ((name, body) in entries) {
                out.putNextEntry(ZipEntry(name))
                out.write(body)
                out.closeEntry()
            }
        }
        return file
    }

    @Test
    fun a_bundle_is_unwrapped_with_a_fingerprint_of_what_was_written() {
        val file = zip(
            mapOf(
                "vorv/manifest.json" to "{\"suiteVersion\":1}".toByteArray(),
                "vorv/metrics.json" to "{\"baseLoss\":1.2}".toByteArray(),
                "vorv/model.gguf" to payload,
            )
        )
        val out = File(tmp.newFolder(), "model.gguf")
        val result = GpuBundleZip.read(file, out) as GpuBundleZip.Result.Ok
        assertEquals("model.gguf", result.bundle.modelName)
        assertEquals(payload.size.toLong(), result.bundle.modelBytes)
        assertTrue(out.isFile)
        assertEquals(payload.size.toLong(), out.length())

        val expected = java.security.MessageDigest.getInstance("SHA-256")
            .digest(payload).joinToString("") { "%02x".format(it) }
        assertEquals(expected, result.bundle.modelSha256)
        assertTrue(result.bundle.manifestText.contains("suiteVersion"))
        assertTrue(result.bundle.metricsText!!.contains("baseLoss"))
    }

    @Test
    fun m2_an_oversized_manifest_is_refused_and_nothing_is_written() {
        val file = zip(
            mapOf(
                "vorv/manifest.json" to ByteArray(2 * 1024 * 1024) { 'a'.code.toByte() },
                "vorv/model.gguf" to payload,
            )
        )
        val out = File(tmp.newFolder(), "model.gguf")
        val result = GpuBundleZip.read(file, out) as GpuBundleZip.Result.Failed
        assertTrue(result.message, result.message.contains("oversized or unreadable manifest"))
        assertTrue("no model may be left behind", !out.exists())
    }

    @Test
    fun m2_the_sidecar_cap_counts_bytes_not_characters() {
        // 700 000 two-byte characters: under a million CHARS, over a megabyte of
        // BYTES. The cap is named in bytes, so this must be refused.
        val text = "é".repeat(700_000).toByteArray(Charsets.UTF_8)
        assertEquals(1_400_000, text.size)
        val file = zip(
            mapOf(
                "vorv/manifest.json" to text,
                "vorv/model.gguf" to payload,
            )
        )
        val out = File(tmp.newFolder(), "model.gguf")
        val result = GpuBundleZip.read(file, out) as GpuBundleZip.Result.Failed
        assertTrue(result.message, result.message.contains("oversized or unreadable manifest"))
        assertTrue("no model may be left behind", !out.exists())
    }

    @Test
    fun m2_an_oversized_archive_is_refused_in_words() {
        val file = tmp.newFile("huge.zip")
        java.io.RandomAccessFile(file, "rw").use { it.setLength(13L * 1024 * 1024 * 1024) }
        val result = GpuBundleZip.read(file, File(tmp.newFolder(), "m.gguf")) as GpuBundleZip.Result.Failed
        assertTrue(result.message, result.message.contains("the largest bundle Vorv imports is 12 GB"))
    }

    @Test
    fun a_zip_without_a_manifest_is_refused_in_words() {
        val file = zip(mapOf("vorv/model.gguf" to payload))
        val result = GpuBundleZip.read(file, File(tmp.newFolder(), "m.gguf")) as GpuBundleZip.Result.Failed
        assertTrue(result.message, result.message.contains("no manifest.json"))
    }

    @Test
    fun a_zip_without_a_model_is_refused_in_words() {
        val file = zip(mapOf("vorv/manifest.json" to "{}".toByteArray()))
        val result = GpuBundleZip.read(file, File(tmp.newFolder(), "m.gguf")) as GpuBundleZip.Result.Failed
        assertTrue(result.message, result.message.contains("no .gguf model"))
    }

    @Test
    fun a_file_that_is_not_a_zip_is_refused_rather_than_thrown() {
        val notZip = tmp.newFile("bundle.zip").apply { writeText("this is not a zip") }
        val result = GpuBundleZip.read(notZip, File(tmp.newFolder(), "m.gguf")) as GpuBundleZip.Result.Failed
        assertTrue(result.message, result.message.contains("is not a zip file"))
    }

    /**
     * #68: the model entry is read first, then a bad manifest refuses the
     * bundle. The old code had already written model.gguf, so a refused bundle
     * left a model at the path a later import serves from.
     */
    @Test
    fun a_read_that_fails_after_the_model_leaves_no_model_and_no_part() {
        val file = zip(
            mapOf(
                "vorv/model.gguf" to payload,
                "vorv/manifest.json" to ByteArray(2 * 1024 * 1024) { 'a'.code.toByte() },
            )
        )
        val dir = tmp.newFolder()
        val out = File(dir, "model.gguf")
        val result = GpuBundleZip.read(file, out) as GpuBundleZip.Result.Failed
        assertTrue(result.message, result.message.contains("oversized or unreadable manifest"))
        assertTrue("no model at the serving path", !out.exists())
        assertEquals("no part file is left behind", 0, dir.listFiles()!!.size)
    }

    /** #69: a second .gguf used to be ignored without a word. */
    @Test
    fun two_models_in_one_bundle_are_refused_rather_than_one_silently_chosen() {
        val file = zip(
            mapOf(
                "vorv/manifest.json" to "{}".toByteArray(),
                "vorv/a.gguf" to payload,
                "vorv/b.gguf" to payload,
            )
        )
        val dir = tmp.newFolder()
        val out = File(dir, "model.gguf")
        val result = GpuBundleZip.read(file, out) as GpuBundleZip.Result.Failed
        assertTrue(result.message, result.message.contains("more than one .gguf"))
        assertTrue("no model at the serving path", !out.exists())
        assertEquals("no part file is left behind", 0, dir.listFiles()!!.size)
    }

    @Test
    fun a_complete_bundle_leaves_only_the_model() {
        val file = zip(
            mapOf(
                "vorv/manifest.json" to "{}".toByteArray(),
                "vorv/model.gguf" to payload,
            )
        )
        val dir = tmp.newFolder()
        val out = File(dir, "model.gguf")
        assertTrue(GpuBundleZip.read(file, out) is GpuBundleZip.Result.Ok)
        assertEquals(listOf("model.gguf"), dir.listFiles()!!.map { it.name }.sorted())
    }

    @Test
    fun an_empty_file_is_refused() {
        val empty = tmp.newFile("bundle.zip")
        val result = GpuBundleZip.read(empty, File(tmp.newFolder(), "m.gguf")) as GpuBundleZip.Result.Failed
        assertTrue(result.message, result.message.contains("holds nothing"))
    }
}
