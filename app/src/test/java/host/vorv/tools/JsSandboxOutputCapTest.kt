package host.vorv.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A script that logs in a loop must not be able to exhaust memory. */
class JsSandboxOutputCapTest {

    @Test
    fun `a runaway log stops at the cap and says so`() {
        val out = StringBuilder()
        val err = StringBuilder()
        val console = JsExecTool.SandboxConsole(out, err)

        repeat(5_000) { console.log("x".repeat(200)) }

        assertTrue("output kept growing without a bound", out.length < 70_000)
        assertTrue("the truncation was silent", out.contains("truncated"))
        assertEquals(0, err.length)
    }

    /**
     * A-197: a line of exactly 65,535 chars plus its newline fills the 64 KiB
     * stream exactly. It is a complete line, not a truncation — but the next
     * write used to vanish with no marker, so the caller could not tell the
     * output was cut. The buffer must say it is full.
     */
    @Test
    fun `a line that exactly fills the buffer is kept whole and later output is marked`() {
        val out = StringBuilder()
        val err = StringBuilder()
        val console = JsExecTool.SandboxConsole(out, err)

        console.log("x".repeat(65_535))

        assertEquals("the exact-fill line is complete", 65_536, out.length)
        assertTrue("an exact fill is not a truncation", !out.contains("truncated"))

        console.log("late")

        assertTrue("output after a full buffer must say it was dropped", out.contains("truncated"))
    }

    @Test
    fun `ordinary output is passed through unchanged`() {
        val out = StringBuilder()
        val err = StringBuilder()
        val console = JsExecTool.SandboxConsole(out, err)

        console.log("hello", 42)
        console.warn("careful")

        assertEquals("hello 42\n", out.toString())
        assertEquals("WARN: careful\n", err.toString())
    }
}
