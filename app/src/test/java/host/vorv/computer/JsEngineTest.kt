package host.vorv.computer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class JsEngineTest {

    private val engine = JsEngine()

    private fun runJs(code: String, timeoutMs: Long = 2_000) = engine.run(code, timeoutMs)

    @Test
    fun `runs ordinary javascript and captures console output`() {
        val r = runJs("console.log('hello'); console.log(2 + 2);")
        assertEquals(listOf("hello", "4"), r.output)
        assertEquals(false, r.timedOut)
    }

    @Test
    fun `standard library works without a network or filesystem`() {
        val r = runJs("console.log(JSON.stringify({a: [1,2,3].map(x => x * 2)}));")
        assertEquals(listOf("""{"a":[2,4,6]}"""), r.output)
    }

    @Test
    fun `java classes are unreachable`() {
        val r = runJs(
            """
            var reached = 'no';
            try { reached = java.lang.System.getenv('PATH'); } catch (e) { reached = 'blocked'; }
            console.log(reached);
            """.trimIndent(),
        )
        assertTrue(r.output.toString(), r.output.first().startsWith("blocked"))
    }

    // A-106: the old case caught every Throwable, so a ReferenceError (no
    // `java` at all) looked identical to a class-name refusal by Shutter.
    // The safe scope is what actually makes both globals absent; Shutter is
    // the second line of defence and cannot be reached from a script that has
    // no Java package objects to resolve. Pin the first line explicitly.
    @Test
    fun `the Java globals do not exist at all`() {
        val r = runJs("console.log(typeof java + ':' + typeof javax + ':' + typeof JavaImporter);")
        assertEquals(listOf("undefined:undefined:undefined"), r.output)
    }

    @Test
    fun `package namespaces are unreachable`() {
        val r = runJs("console.log(typeof Packages);")
        assertEquals(listOf("undefined"), r.output)
    }

    @Test
    fun `a runaway loop is stopped and reported as a timeout`() {
        val r = runJs("while (true) { }", timeoutMs = 500)
        assertTrue(r.timedOut)
    }

    @Test
    fun `output is capped so a noisy script cannot exhaust memory`() {
        val small = JsEngine(maxOutput = 64)
        val r = small.run("for (var i = 0; i < 100; i++) console.log('x'.repeat(50));", 2_000)
        assertTrue(r.output.size < 100)
        assertTrue(
            "cap was ${r.output.joinToString("\n").length} chars: ${r.output}",
            r.output.joinToString("\n").length <= 64,
        )
    }

    @Test
    fun `one very long line is cut to the cap, not allowed to overshoot it`() {
        val r = JsEngine(maxOutput = 64).run("console.log('x'.repeat(500));", 2_000)
        assertEquals(1, r.output.size)
        assertEquals("the cap counts the line plus its newline", 63, r.output[0].length)
    }

    @Test
    fun `the caller's budget is the budget that is enforced`() {
        // A-260: a stopwatch bound (<900 ms) failed on a loaded machine. The
        // defect behind it was a 1 s floor, so the test asserts the deadline
        // itself on a pinned clock — exact, and no machine speed can change it.
        val pinned = JsEngine(now = { 10_000L })
        assertEquals(
            "a 100 ms budget must end 100 ms from now, not one second later",
            10_100L,
            pinned.deadlineFor(100),
        )
        assertEquals("a zero budget must still produce a deadline", 10_001L, pinned.deadlineFor(0))

        // And a past deadline still stops the interpreter.
        assertTrue(JsEngine(now = { 0L }).run("while (true) { }", timeoutMs = 1).timedOut)
    }

    @Test
    fun `a normal timeout does not wedge the engine`() {
        assertTrue(engine.run("while (true) { }", timeoutMs = 100).timedOut)
        val after = engine.run("console.log('after');", timeoutMs = 2_000)
        assertEquals(listOf("after"), after.output)
    }

    @Test
    fun `a syntax error is reported, not swallowed`() {
        val r = runJs("console.log(")
        assertTrue(r.output.isNotEmpty())
        assertEquals(false, r.timedOut)
    }

    @Test
    fun `the deadline stops the interpreter instead of abandoning its thread`() {
        val r = runJs("try { while (true) { } } catch (e) { console.log('caught'); }", timeoutMs = 500)
        assertTrue(r.timedOut)
        assertTrue("the script regained control after its deadline", r.output.none { it.contains("caught") })
        assertTrue("the interpreter thread outlived the run", jsThreads().isEmpty())
    }

    private fun jsThreads(): List<Thread> =
        Thread.getAllStackTraces().keys.filter { it.name == "vorv-js" && it.isAlive }
}
