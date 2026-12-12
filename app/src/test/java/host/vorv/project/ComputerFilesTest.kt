package host.vorv.project

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * docs/RULES.md: the reader keeps the phone folder AND must reach Vorv's own
 * computer. These tests build a real root file system on disk and read it.
 */
class ComputerFilesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun computer(): Pair<ComputerFiles, File> {
        val rootfs = File(tmp.root, "linux/rootfs")
        File(rootfs, "root").mkdirs()
        File(rootfs, "etc").mkdirs()
        // proot binds filesDir/linux/home over /root, so that is where a
        // program inside the guest writes, and where the reader must look.
        val home = File(rootfs.parentFile, "home").apply { mkdirs() }
        File(home, "notes.md").writeText("# My notes\nThe car is blue.\n")
        File(rootfs, "etc/os-release").writeText("PRETTY_NAME=\"Debian GNU/Linux 12\"\n")
        return ComputerFiles(rootfs) to rootfs
    }

    @Test
    fun `a file a program wrote to its home is read through the folder reader`() {
        val (files, rootfs) = computer()
        // A compiled program writes its output to ~, which proot binds here.
        val home = File(rootfs.parentFile, "home")
        File(home, "hello.txt").writeText("hello from inside the Linux system\n")

        assertEquals(
            "the output of a program inside the guest must be readable",
            "hello from inside the Linux system\n",
            files.read("/root/hello.txt"),
        )
        assertTrue(
            "the home listing must show what the guest wrote",
            files.list(ComputerFiles.HOME).any { it.path == "/root/hello.txt" },
        )
        assertEquals(
            "the reader reads the same folder the guest is given as home",
            File(home, "hello.txt").canonicalPath,
            files.resolve("/root/hello.txt")!!.canonicalPath,
        )
    }

    @Test
    fun `a file that exists only in Vorv's computer is listed and read`() {
        val (files, _) = computer()

        val listing = files.list(ComputerFiles.HOME)
        assertTrue(
            "the home listing must hold the file: $listing",
            listing.any { it.path == "/root/notes.md" && !it.isDir && it.sizeBytes > 0 },
        )
        assertEquals(
            "# My notes\nThe car is blue.\n",
            files.read("/root/notes.md"),
        )
        assertEquals("Vorv's computer · /root", files.label(ComputerFiles.HOME))
        assertTrue("a real computer is ready", files.ready)
        assertNull("no warning when the computer is there", files.note())
    }

    @Test
    fun `the whole computer is reachable by its real path`() {
        val (files, rootfs) = computer()

        assertTrue(
            "the root lists its top folders: ${files.list(ComputerFiles.ROOT)}",
            files.list(ComputerFiles.ROOT).any { it.path == "/etc" && it.isDir },
        )
        assertEquals(
            "PRETTY_NAME=\"Debian GNU/Linux 12\"\n",
            files.read("/etc/os-release"),
        )
        assertEquals(
            "the reader uses the path this build really uses",
            File(rootfs, "etc/os-release").absolutePath,
            files.resolve("/etc/os-release")!!.absolutePath,
        )
    }

    @Test
    fun `a path cannot climb out of the computer`() {
        val (files, rootfs) = computer()
        File(rootfs.parentFile, "outside.txt").writeText("not yours")

        assertNull(files.resolve("/../outside.txt"))
        assertNull("the guest home must not be a way out", files.resolve("/root/../../outside.txt"))
        assertNull("a symlink in the home must not escape", files.read("/root/../../outside.txt"))
        assertNull("no bytes of a file outside", files.read("/../outside.txt"))
        assertTrue("nothing outside is listed", files.list("/..").isEmpty())
    }

    @Test
    fun `a computer that is not set up says so in one plain line`() {
        val rootfs = File(tmp.root, "linux/rootfs") // never created
        val files = ComputerFiles(rootfs)

        assertFalse(files.ready)
        assertTrue(files.list().isEmpty())
        assertNull(files.read("/root/notes.md"))
        val note = files.note()
        assertNotNull("there must be one plain line", note)
        assertTrue("the line must say it is not set up: $note", note!!.contains("not set up"))
        assertTrue("the line must say the phone side still works: $note", note.contains("phone folder"))
    }

    @Test
    fun `the prompt summary names the real paths, and the plain line when empty`() {
        val (files, _) = computer()
        val summary = files.summary()
        assertTrue(summary.ready)
        assertEquals("/root", summary.home)
        assertEquals("/", summary.root)
        assertTrue(summary.paths.any { it == "/root/notes.md" })
        assertNull(summary.note)

        val empty = ComputerFiles(File(tmp.root, "never-provisioned/rootfs")).summary()
        assertFalse(empty.ready)
        assertTrue("the plain line travels with the summary", empty.note!!.contains("not set up"))
        assertTrue(empty.paths.isEmpty())
    }
}
