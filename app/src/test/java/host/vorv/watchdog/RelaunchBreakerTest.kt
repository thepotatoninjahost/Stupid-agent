package host.vorv.watchdog

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * #122: the relaunch timestamps used to live only in the watchdog process's
 * memory, so a crash loop that also killed the watchdog reset the breaker and
 * relaunched forever. A fresh instance — a new process — must still see the
 * earlier relaunches.
 */
class RelaunchBreakerTest {

    @Test
    fun `a new breaker instance sees the relaunches recorded by the last process`() {
        val dir = Files.createTempDirectory("vorv-breaker").toFile()
        val file = File(dir, "relaunch_times")
        try {
            val firstProcess = RelaunchBreaker(file)
            repeat(5) { i -> assertTrue("relaunch $i must be allowed", firstProcess.allow(1_000L + i)) }

            val afterRestart = RelaunchBreaker(file)
            assertFalse(
                "the sixth relaunch in the window must be refused after a restart",
                afterRestart.allow(1_100L),
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `old timestamps age out of the window`() {
        val dir = Files.createTempDirectory("vorv-breaker-window").toFile()
        val file = File(dir, "relaunch_times")
        try {
            val breaker = RelaunchBreaker(file)
            repeat(5) { i -> assertTrue(breaker.allow(1_000L + i)) }

            val later = 1_000L + RelaunchBreaker.RELAUNCH_WINDOW_MS + 10_000L
            assertTrue("after the window a relaunch is allowed again", breaker.allow(later))
        } finally {
            dir.deleteRecursively()
        }
    }
}
