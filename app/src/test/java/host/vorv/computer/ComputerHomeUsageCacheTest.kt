package host.vorv.computer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * #10: `Computer.run` asks for the workspace size before every tool call, and
 * the answer is one stat per file under a tree that can hold 512 MB.
 *
 * The claim this test exercises is that the reading is reused for
 * [ComputerHome.USAGE_TTL_MS] and refreshed after it — not the quota rule
 * itself, which [ComputerTest] covers.
 */
class ComputerHomeUsageCacheTest {

    private var clock = 0L

    private fun home(): ComputerHome {
        val root = File(System.getProperty("java.io.tmpdir"), "computer-usage-${System.nanoTime()}")
        return ComputerHome(root, now = { clock })
    }

    @Test
    fun `one walk serves every check inside the window`() {
        val home = home()
        home.provision()
        File(home.homeDir, "a.bin").writeBytes(ByteArray(1_000))

        clock = 1_000
        assertEquals(1_000L, home.usedBytes())

        // Added after the reading: invisible until the window expires.
        File(home.homeDir, "b.bin").writeBytes(ByteArray(1_000))
        clock = 2_000
        assertEquals("no second walk inside the window", 1_000L, home.usedBytes())
        assertEquals(1_000L, home.usedBytes())

        clock = 1_000 + ComputerHome.USAGE_TTL_MS
        assertEquals("the window expired, so the tree is walked again", 2_000L, home.usedBytes())
    }

    @Test
    fun `a symlink to a file or folder outside is not counted`() {
        val home = home()
        home.provision()
        File(home.homeDir, "real.bin").writeBytes(ByteArray(1_000))

        val outside = File(System.getProperty("java.io.tmpdir"), "computer-outside-${System.nanoTime()}")
        outside.mkdirs()
        val big = File(outside, "big.bin").apply { writeBytes(ByteArray(50_000)) }
        java.nio.file.Files.createSymbolicLink(File(home.homeDir, "link.bin").toPath(), big.toPath())
        java.nio.file.Files.createSymbolicLink(File(home.homeDir, "linkdir").toPath(), outside.toPath())

        clock = 1_000
        assertEquals("only the regular file under the home is ours", 1_000L, home.usedBytes())
    }

    @Test
    fun `two overlapping reservations cannot both pass the quota`() {
        val home = home()
        home.provision()
        File(home.homeDir, "used.bin").writeBytes(ByteArray(50))

        clock = 1_000
        assertTrue(home.reserve(40, quotaBytes = 100))
        assertFalse("the second run must see the first run's promise", home.reserve(40, quotaBytes = 100))
        home.release(40)
        assertTrue(home.reserve(40, quotaBytes = 100))
        home.release(40)
    }

    @Test
    fun `a clock that goes backwards re-walks instead of serving forever`() {
        val home = home()
        home.provision()
        File(home.homeDir, "a.bin").writeBytes(ByteArray(1_000))

        clock = 10_000
        assertEquals(1_000L, home.usedBytes())

        File(home.homeDir, "b.bin").writeBytes(ByteArray(1_000))
        clock = 500
        assertEquals("a backwards clock must not pin a stale size", 2_000L, home.usedBytes())
    }
}
