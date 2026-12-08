package host.vorv.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebVerdictTest {

    @Test
    fun `all checks passing and a clean console is a pass`() {
        val v = WebVerdict.fromEvaluation(
            """{"ok":true,"checks":[{"name":"title","pass":true}]}""", emptyList(),
        )
        assertTrue(v.ok)
        assertEquals(1, v.checks.size)
    }

    @Test
    fun `an escaped string answer is unwrapped`() {
        val v = WebVerdict.fromEvaluation(
            "\"{\\\"ok\\\":true,\\\"checks\\\":[{\\\"name\\\":\\\"a\\\",\\\"pass\\\":true}]}\"", emptyList(),
        )
        assertTrue(v.ok)
    }

    @Test
    fun `a failing check fails the run even when the page says ok`() {
        val v = WebVerdict.fromEvaluation(
            """{"ok":true,"checks":[{"name":"add","pass":false,"detail":"got 3, want 4"}]}""", emptyList(),
        )
        assertFalse(v.ok)
        assertTrue(v.reason!!.contains("1 of 1"))
    }

    @Test
    fun `a console error fails an otherwise clean run`() {
        val v = WebVerdict.fromEvaluation(
            """{"ok":true,"checks":[{"name":"x","pass":true}]}""",
            listOf("Uncaught TypeError: x is undefined (app.js:7)"),
        )
        assertFalse(v.ok)
        assertTrue(v.reason!!.contains("JavaScript error"))
    }

    @Test
    fun `no checks at all is a failure, not a pass`() {
        val v = WebVerdict.fromEvaluation("""{"ok":true,"checks":[]}""", emptyList())
        assertFalse(v.ok)
        assertTrue(v.reason!!.contains("no checks ran"))
    }

    @Test
    fun `null or empty evaluation fails with a stated reason`() {
        listOf(null, "", "null", "\"\"").forEach { raw ->
            val v = WebVerdict.fromEvaluation(raw, emptyList())
            assertFalse("raw=$raw must fail", v.ok)
            assertTrue(v.reason!!.contains("nothing was verified"))
        }
    }

    @Test
    fun `a thrown script is reported as the reason`() {
        val v = WebVerdict.fromEvaluation("""{"error":"TypeError: boom"}""", emptyList())
        assertFalse(v.ok)
        assertTrue(v.reason!!.contains("TypeError: boom"))
    }

    @Test
    fun `a result with no ok field is refused even when every check passed`() {
        // #165: the contract is {ok:true, checks:[…]}; an absent field used to
        // read as "not false" and the run passed.
        val v = WebVerdict.fromEvaluation(
            """{"checks":[{"name":"title","pass":true}]}""", emptyList(),
        )
        assertFalse("a script that forgot the contract must not pass", v.ok)
        assertTrue(v.reason!!.contains("ok"))
    }

    @Test
    fun `garbage output fails instead of being optimistically accepted`() {
        val v = WebVerdict.fromEvaluation("<html>404</html>", emptyList())
        assertFalse(v.ok)
        assertTrue(v.reason!!.contains("not JSON"))
    }

    /**
     * A-219: the opposite direction — the page says it is not ok while every
     * check passed — had no case, so deleting that arm left the suite green.
     */
    @Test
    fun `a page that reports itself not ok fails even when checks pass`() {
        val v = WebVerdict.fromEvaluation(
            """{"ok":false,"checks":[{"name":"x","pass":true}]}""", emptyList(),
        )
        assertFalse(v.ok)
        assertTrue(v.reason!!.contains("not ok"))
    }

    @Test
    fun `the report carries the console errors`() {
        val v = WebVerdict.fromEvaluation(
            """{"ok":true,"checks":[{"name":"x","pass":true}]}""",
            listOf("Uncaught TypeError: boom (app.js:9)"),
        )
        val report = v.report()
        assertTrue(report.contains("page errors:"))
        assertTrue(report.contains("Uncaught TypeError: boom"))
    }

    @Test
    fun `the report lists every failing check by name`() {
        val v = WebVerdict.fromEvaluation(
            """{"checks":[{"name":"save","pass":false},{"name":"load","pass":true}]}""", emptyList(),
        )
        val report = v.report()
        assertTrue(report.startsWith("FAIL"))
        assertTrue(report.contains("FAIL save"))
        assertTrue(report.contains("ok   load"))
    }

    /**
     * A-97: the detail is parsed but was never printed, so the one sentence
     * that says why a check failed was dropped from the report the owner reads.
     */
    @Test
    fun `the report carries the detail of a failed check`() {
        val v = WebVerdict.fromEvaluation(
            """{"ok":true,"checks":[{"name":"add","pass":false,"detail":"got 3, want 4"}]}""",
            emptyList(),
        )
        val report = v.report()
        assertTrue("the failure reason must be in the report: $report", report.contains("got 3, want 4"))
    }
}
