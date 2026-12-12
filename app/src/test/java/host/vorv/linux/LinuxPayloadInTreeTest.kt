package host.vorv.linux

import com.google.gson.JsonParser
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest

/**
 * The app must carry a real computer, not a description of one.
 *
 * This test reads the payload that is about to be packaged: the Debian 12 root
 * file system as a gzipped tar, and proot with its loader. It fails on a tree
 * whose `assets/forge/linux` holds only `toolchain.json` — the state the owner
 * reported — and on a tar that is not Debian or does not match its pinned
 * sha256 in `tools/forge/runtime-manifest.json`.
 *
 * What it does NOT prove: that proot starts on a phone. That needs an arm64
 * Android device; a host JVM cannot execute that binary.
 */
class LinuxPayloadInTreeTest {

    /** From the module directory or the repo root — tests run from `app/`. */
    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir")).canonicalFile
        while (dir != null) {
            val candidate = File(dir, relative)
            if (candidate.exists()) return candidate
            dir = dir.parentFile
        }
        return File(System.getProperty("user.dir"), relative)
    }

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().buffered().use { input ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private val rootfs = repoFile("app/src/main/assets/forge/linux/rootfs.tar")
    private val proot = repoFile("app/src/main/jniLibs/arm64-v8a/libforge-proot.so")
    private val loader = repoFile("app/src/main/jniLibs/arm64-v8a/libforge-proot-loader.so")
    private val manifest = repoFile("tools/forge/runtime-manifest.json")

    @Test
    fun `the APK carries a real Debian root file system`() {
        assertTrue(
            "the root file system must be in this tree at $rootfs — run tools/forge/fetch-linux.sh",
            rootfs.isFile,
        )
        assertTrue(
            "a base Debian packing under 20 MB is not a full apt userland: ${rootfs.length()} bytes",
            rootfs.length() > 20_000_000L,
        )

        val magic = rootfs.inputStream().use { stream ->
            val head = ByteArray(2)
            stream.read(head)
            head
        }
        assertEquals("the asset must be gzip, whatever it is called: 1f 8b", 0x1f, magic[0].toInt() and 0xff)
        assertEquals(0x8b, magic[1].toInt() and 0xff)

        val names = HashSet<String>()
        var debian = ""
        GzipCompressorInputStream(rootfs.inputStream().buffered()).use { gz ->
            TarArchiveInputStream(gz).use { tar ->
                var entry = tar.nextEntry
                while (entry != null) {
                    names += entry.name
                    if (!entry.isDirectory && entry.name == "etc/debian_version") {
                        debian = tar.readBytes().toString(Charsets.UTF_8)
                    }
                    entry = tar.nextEntry
                }
            }
        }
        assertTrue(
            "these are the pieces a usable Debian needs: /etc/debian_version, /usr/bin/sh, " +
                "/usr/bin/dash, /usr/bin/apt-get; found ${names.size} entries",
            names.containsAll(listOf("etc/debian_version", "usr/bin/sh", "usr/bin/dash", "usr/bin/apt-get")),
        )
        assertTrue("a base Debian has thousands of files; found ${names.size}", names.size > 3_000)
        assertTrue("the tree must be Debian 12, read: '$debian'", debian.trim().startsWith("12."))
    }

    @Test
    fun `the root file system matches its pinned sha256`() {
        assertTrue("the manifest must be readable at $manifest", manifest.isFile)
        val json = JsonParser.parseString(manifest.readText()).asJsonObject
        val pinned = json.getAsJsonObject("linuxSystem")
            .getAsJsonObject("rootfs")
            .get("sha256").asString
        assertTrue("the rootfs must exist before it can be hashed", rootfs.isFile)
        assertEquals(
            "the asset must be the pinned Debian layer, not some other tree",
            pinned,
            sha256(rootfs),
        )
    }

    @Test
    fun `the launcher and its loader are in this tree for arm64`() {
        assertTrue(
            "proot must be at $proot — run tools/forge/fetch-linux.sh",
            proot.isFile && proot.length() > 100_000L,
        )
        assertTrue("proot's loader must be at $loader", loader.isFile && loader.length() > 10_000L)
        val head = proot.inputStream().use { stream ->
            val bytes = ByteArray(20)
            stream.read(bytes)
            bytes
        }
        assertEquals("proot must be an ELF file", 0x7f, head[0].toInt() and 0xff)
        assertEquals('E'.code, head[1].toInt() and 0xff)
        // e_machine at offset 18, little endian: 0xB7 is AArch64.
        val machine = (head[18].toInt() and 0xff) or ((head[19].toInt() and 0xff) shl 8)
        assertEquals("proot must be arm64 (AArch64), found e_machine=$machine", 0xb7, machine)
        val text = String(proot.readBytes(), Charsets.ISO_8859_1)
        assertTrue(
            "this build must honour PROOT_LOADER, or proot looks for its loader in a Termux path",
            text.contains("PROOT_LOADER"),
        )
    }
}
