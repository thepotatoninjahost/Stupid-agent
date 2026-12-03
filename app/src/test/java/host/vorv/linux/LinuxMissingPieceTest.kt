package host.vorv.linux

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * A-58: a build whose proot or proot loader was never unpacked returned
 * `timedOut = true`. The tools turn that flag into "the command timed out", so
 * the model and the owner went looking at slow commands instead of a runtime
 * that cannot start at all.
 */
class LinuxMissingPieceTest {

    @Test
    fun `a missing proot or loader is a setup failure, not a timeout`() {
        val shell = LinuxSystem.missingPiece("proot is not unpacked on this install")

        assertFalse("nothing ran, so nothing can have timed out", shell.timedOut)
        assertFalse("a missing piece is never a successful run", shell.ok)
        assertEquals(-1, shell.exitCode)
        assertEquals("proot is not unpacked on this install", shell.error)
        assertEquals("", shell.output)
    }
}
