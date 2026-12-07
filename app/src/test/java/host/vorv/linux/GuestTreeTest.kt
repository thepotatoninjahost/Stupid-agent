package host.vorv.linux

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * The guest tree check that turned proot's bare `execve("/usr/bin/sh"): No such
 * file or directory` into a named cause.
 */
class GuestTreeTest {

    private val rootfs: File = Files.createTempDirectory("vorv-guest-tree").toFile()

    private fun file(path: String): File =
        File(rootfs, path).apply {
            parentFile?.mkdirs()
            writeText("x")
        }

    private fun wholeTree() {
        file("etc/debian_version")
        file("usr/bin/dash")
        file("usr/bin/tar")
        file("usr/bin/dpkg-deb")
        file("usr/bin/apt-get")
        file("usr/lib/aarch64-linux-gnu/libc.so.6")
        file("usr/lib/aarch64-linux-gnu/ld-linux-aarch64.so.1")
        Files.createSymbolicLink(File(rootfs, "lib").toPath(), java.nio.file.Paths.get("usr/lib"))
        Files.createSymbolicLink(
            File(rootfs, "lib/ld-linux-aarch64.so.1").toPath(),
            java.nio.file.Paths.get("aarch64-linux-gnu/ld-linux-aarch64.so.1"),
        )
        Files.createDirectories(File(rootfs, "usr/bin").toPath())
        Files.createSymbolicLink(
            File(rootfs, "usr/bin/sh").toPath(),
            java.nio.file.Paths.get("dash"),
        )
        Files.createSymbolicLink(File(rootfs, "bin").toPath(), java.nio.file.Paths.get("usr/bin"))
    }

    @Test
    fun `a whole Debian tree passes`() {
        wholeTree()
        assertEquals(emptyList<String>(), GuestTree.broken(rootfs))
    }

    @Test
    fun `a missing program is named`() {
        wholeTree()
        File(rootfs, "usr/bin/dpkg-deb").delete()
        val broken = GuestTree.broken(rootfs)
        assertEquals(1, broken.size)
        assertTrue(broken[0], broken[0].startsWith("usr/bin/dpkg-deb — missing"))
    }

    @Test
    fun `a dangling shell symlink is named, not passed as fine`() {
        wholeTree()
        File(rootfs, "usr/bin/dash").delete()
        val broken = GuestTree.broken(rootfs)
        assertTrue("bin/sh must be reported", broken.any { it.startsWith("bin/sh — missing") })
        assertTrue("usr/bin/dash must be reported", broken.any { it.startsWith("usr/bin/dash — missing") })
    }

    @Test
    fun `a symlink pointing outside the tree is refused`() {
        wholeTree()
        File(rootfs, "usr/lib/aarch64-linux-gnu/libc.so.6").delete()
        Files.createSymbolicLink(
            File(rootfs, "usr/lib/aarch64-linux-gnu/libc.so.6").toPath(),
            java.nio.file.Paths.get("../../../../../../etc/passwd"),
        )
        val broken = GuestTree.broken(rootfs)
        assertTrue(
            broken.toString(),
            broken.any { it.startsWith("usr/lib/aarch64-linux-gnu/libc.so.6 — ") },
        )
    }

    /**
     * #120: the "symlink to itself" branch compared a guest-relative path with
     * File.path (absolute), so it was dead and the loop ran to the link cap.
     */
    @Test
    fun `a symlink to itself is named as one, not as a link that never ends`() {
        wholeTree()
        val tar = File(rootfs, "usr/bin/tar")
        tar.delete()
        Files.createSymbolicLink(tar.toPath(), java.nio.file.Paths.get("tar"))

        val broken = GuestTree.broken(rootfs)
        assertTrue(
            broken.toString(),
            broken.any { it == "usr/bin/tar — is a symlink to itself" },
        )
    }

    // A-154: the 16-link budget was never reached by the fixtures.
    @Test
    fun `a seventeen-link chain is reported as a link that never ends`() {
        wholeTree()
        val tar = File(rootfs, "usr/bin/tar")
        tar.delete()
        Files.createSymbolicLink(tar.toPath(), java.nio.file.Paths.get("chain0"))
        for (i in 0 until 16) {
            Files.createSymbolicLink(
                File(rootfs, "usr/bin/chain$i").toPath(),
                java.nio.file.Paths.get(if (i == 15) "dash" else "chain${i + 1}"),
            )
        }
        val broken = GuestTree.broken(rootfs)
        assertTrue(
            broken.toString(),
            broken.any { it == "usr/bin/tar — is a symlink that never ends" },
        )
    }

    @Test
    fun `a two-link cycle is reported instead of looping`() {
        wholeTree()
        val tar = File(rootfs, "usr/bin/tar")
        tar.delete()
        Files.createSymbolicLink(tar.toPath(), java.nio.file.Paths.get("cycle"))
        Files.createSymbolicLink(File(rootfs, "usr/bin/cycle").toPath(), java.nio.file.Paths.get("tar"))
        val broken = GuestTree.broken(rootfs)
        assertTrue(
            broken.toString(),
            broken.any { it.startsWith("usr/bin/tar — ") },
        )
    }

    @Test
    fun `a required path that is a folder is named as one`() {
        wholeTree()
        File(rootfs, "usr/bin/sh").delete()
        File(rootfs, "usr/bin/sh").mkdirs()
        val broken = GuestTree.broken(rootfs)
        assertTrue(
            broken.toString(),
            broken.any { it == "bin/sh — is a folder, not a file" ||
                it == "usr/bin/sh — is a folder, not a file" },
        )
    }

    @Test
    fun `the message tells the owner the system was refused, not half-started`() {
        val words = GuestTree.describe(listOf("bin/sh — missing"))
        assertTrue(words.contains("refused"))
        assertTrue(words.contains("bin/sh — missing"))
    }
}
