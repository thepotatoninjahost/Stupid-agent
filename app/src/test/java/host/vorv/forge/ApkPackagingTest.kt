package host.vorv.forge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * #232: Android 11+ installs an APK only if `resources.arsc` is stored
 * uncompressed and 4-byte aligned; the repacker used to DEFLATE every template
 * entry, so every build_app result was refused with -124 after apksigner had
 * happily verified the signature. These cases pin both halves: the packing
 * keeps stored entries stored and aligned, and the read-back gate names a
 * compressed or misaligned archive instead of letting it be signed.
 */
class ApkPackagingTest {

    private fun tempDir(): File =
        Files.createTempDirectory("vorv-apk").toFile().apply { deleteOnExit() }

    private fun template(dir: File): File {
        val f = File(dir, "template.apk")
        ZipOutputStream(f.outputStream()).use { z ->
            z.putNextEntry(ZipEntry("AndroidManifest.xml").apply { method = ZipEntry.DEFLATED })
            z.write("binary manifest bytes".toByteArray())
            z.closeEntry()
            val arsc = ByteArray(40) { it.toByte() }
            z.putNextEntry(
                ZipEntry("resources.arsc").apply {
                    method = ZipEntry.STORED
                    size = arsc.size.toLong()
                    compressedSize = arsc.size.toLong()
                    crc = CRC32().apply { update(arsc) }.value
                },
            )
            z.write(arsc)
            z.closeEntry()
        }
        return f
    }

    /**
     * The packer that the phone actually runs (packApk, no template) must put
     * resources.arsc on a 4-byte boundary even when the entry before it leaves
     * an odd offset and the JVM adds its own extended-timestamp extra. On the
     * bundled JDK 17 the old packer wrote resources.arsc at offset 537 on the
     * emulator ("stored but not 4-byte aligned"), which the installer refuses.
     */
    @Test
    fun `packApk aligns resources arsc after an odd-sized neighbour`() {
        val dir = tempDir()
        val out = File(dir, "built.apk")
        val dex = File(dir, "classes.dex").apply { writeBytes(ByteArray(65) { 3 }) }
        val manifest = ByteArray(301) { 1 }
        val arsc = ByteArray(688) { 2 }
        packApk(
            manifest = manifest,
            resources = mapOf("res/values/strings.xml" to ByteArray(17) { 4 }),
            arsc = arsc,
            dex = dex,
            out = out,
        )
        assertEquals("resources.arsc must start on a 4-byte boundary", 0L, dataOffset(out, "resources.arsc") % 4)
        assertTrue("the fresh APK must pass its own install gate", packagingProblems(out).isEmpty())
        ZipFile(out).use { z ->
            assertEquals("AndroidManifest.xml", manifest.size, z.getEntry("AndroidManifest.xml").size.toInt())
            assertEquals(688, z.getEntry("resources.arsc").size.toInt())
            assertNotNull(z.getEntry("classes.dex"))
        }
    }

    @Test
    fun `packing keeps resources arsc stored and 4-byte aligned`() {
        val dir = tempDir()
        val out = File(dir, "app.apk")
        val dex = File(dir, "classes.dex").apply { writeBytes(ByteArray(64) { 7 }) }

        packApkFrom(template(dir), dex, out)

        assertEquals(
            "resources.arsc must stay uncompressed",
            ZipEntry.STORED,
            ZipFile(out).use { it.getEntry("resources.arsc").method },
        )
        assertEquals("stored data must start on a 4-byte boundary", 0L, dataOffset(out, "resources.arsc") % 4)
        assertTrue("the packed APK must pass its own install gate", packagingProblems(out).isEmpty())
        ZipFile(out).use { z ->
            assertEquals(
                "a deflated template entry must stay deflated",
                ZipEntry.DEFLATED,
                z.getEntry("AndroidManifest.xml").method,
            )
            assertNotNull("the new dex must be in the archive", z.getEntry("classes.dex"))
        }
    }

    @Test
    fun `a repacked apk with a compressed resources arsc is rejected`() {
        val dir = tempDir()
        val bad = File(dir, "bad.apk")
        ZipOutputStream(bad.outputStream()).use { z ->
            z.putNextEntry(ZipEntry("resources.arsc"))
            z.write(ByteArray(8))
            z.closeEntry()
        }

        val problems = packagingProblems(bad)
        assertTrue(
            "a compressed resources.arsc must be named: $problems",
            problems.any { it.contains("resources.arsc") && it.contains("compressed") },
        )
    }

    @Test
    fun `a stored entry that is not 4-byte aligned is reported`() {
        val dir = tempDir()
        val bad = File(dir, "bad-align.apk")
        val data = ByteArray(8)
        ZipOutputStream(bad.outputStream()).use { z ->
            z.putNextEntry(
                ZipEntry("raw.bin").apply {
                    method = ZipEntry.STORED
                    size = data.size.toLong()
                    compressedSize = data.size.toLong()
                    crc = CRC32().apply { update(data) }.value
                },
            )
            z.write(data)
            z.closeEntry()
        }
        // "raw.bin" is 7 bytes: the first local header is 30 + 7 = 37 bytes, so
        // the stored data starts unaligned. This is what the padding prevents.
        assertEquals(1L, dataOffset(bad, "raw.bin") % 4)

        val problems = packagingProblems(bad)
        assertTrue(
            "a misaligned stored entry must be named: $problems",
            problems.any { it.contains("raw.bin") && it.contains("aligned") },
        )
    }

    /** Reads the data offset out of the local header, independently of the production parser. */
    private fun dataOffset(apk: File, name: String): Long {
        val bytes = apk.readBytes()
        val needle = name.toByteArray(Charsets.UTF_8)
        var i = 0
        while (i + 30 + needle.size <= bytes.size) {
            if (bytes[i] == 0x50.toByte() && bytes[i + 1] == 0x4b.toByte() &&
                bytes[i + 2] == 0x03.toByte() && bytes[i + 3] == 0x04.toByte()
            ) {
                val nameLen = le16(bytes, i + 26)
                val extraLen = le16(bytes, i + 28)
                if (nameLen == needle.size &&
                    bytes.copyOfRange(i + 30, i + 30 + nameLen).contentEquals(needle)
                ) {
                    return (i + 30 + nameLen + extraLen).toLong()
                }
            }
            i++
        }
        throw AssertionError("no local header for $name")
    }

    private fun le16(b: ByteArray, offset: Int): Int =
        (b[offset].toInt() and 0xff) or ((b[offset + 1].toInt() and 0xff) shl 8)
}
