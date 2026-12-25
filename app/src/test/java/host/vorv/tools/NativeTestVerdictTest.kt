package host.vorv.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The zero-step branch of native_test's verdict, pinned directly.
 *
 * Old code computed `ranAnything = checks.isNotEmpty()`. The "app opens" check
 * is always recorded before any step, so that branch was unreachable and a run
 * with zero steps returned PASS as soon as the app opened. The verdict now
 * needs at least one step to have run, and the no-steps branch is reachable
 * and tested here.
 */
class NativeTestVerdictTest {

    private val pkg = "host.vorv.app.todo"

    @Test
    fun `no steps run with no failures is a failure, not a pass`() {
        val verdict = nativeTestVerdict(listOf("ok   app opens"), emptyList(), stepsRun = 0, pkg = pkg)
        assertFalse("zero steps must never pass", verdict.ok)
        assertEquals("FAIL — nothing was verified", verdict.header)
        assertEquals("no steps ran, so the app is not proven to work", verdict.error)
    }

    @Test
    fun `a passing step with no failures is a pass`() {
        val verdict = nativeTestVerdict(
            listOf("ok   app opens", "ok   #1 click 'Todos'"),
            emptyList(),
            stepsRun = 1,
            pkg = pkg,
        )
        assertTrue(verdict.ok)
        assertTrue(verdict.header.startsWith("PASS — app installed, opened and every step behaved"))
        assertNull(verdict.error)
    }

    @Test
    fun `a failed check fails the run even when steps ran`() {
        val checks = listOf("ok   app opens", "FAIL #1 click 'Todos'  (nothing clickable matched)", "ok   #2 assert_text 'Done'")
        val verdict = nativeTestVerdict(checks, checks.drop(1).take(1), stepsRun = 2, pkg = pkg)
        assertFalse(verdict.ok)
        assertEquals("FAIL — 1 of 3 checks failed ($pkg)", verdict.header)
        assertTrue(verdict.error.orEmpty().contains("click 'Todos'"))
    }

    @Test
    fun `a failure before any step ran names the failing check, not nothing verified`() {
        val checks = listOf("FAIL app opens  (it never came to the screen)")
        val verdict = nativeTestVerdict(checks, checks, stepsRun = 0, pkg = pkg)
        assertFalse(verdict.ok)
        assertEquals("FAIL — 1 of 1 checks failed ($pkg)", verdict.header)
        assertTrue(verdict.error.orEmpty().contains("app opens"))
    }
}
