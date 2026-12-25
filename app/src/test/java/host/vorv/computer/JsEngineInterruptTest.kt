package host.vorv.computer

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Review #16: Rhino's instruction observer cannot stop a thread that is inside
 * a long native (Java) call such as JSON.stringify over millions of values.
 * The old engine kept that one worker forever and refused every later script.
 * A real fix runs the interpreter in a killable process, so the deadline ends
 * the stuck process and the next script still runs.
 */
class JsEngineInterruptTest {

    @Test
    fun `a script stuck in a native call is killed and the next script runs`() {
        val engine = JsEngine()
        // JSON.stringify walks the array in Rhino's native Java code. The
        // instruction observer is not called inside it, so the deadline cannot
        // stop the worker while it serializes the 33 MB result.
        val stuckCode = "var x = JSON.stringify(new Array(3000000).fill('abcdefghij'));"

        val stuck = engine.run(stuckCode, timeoutMs = 500)
        assertTrue("the native call must exceed its deadline", stuck.timedOut)

        val next = engine.run("console.log('after');", timeoutMs = 4_000)
        assertFalse(
            "the engine was wedged by the stuck native call: ${next.error}",
            next.error?.contains("still stuck") == true,
        )
        assertTrue(
            "the next script must run after the stuck process is killed: output=${next.output} error=${next.error}",
            next.output.contains("after"),
        )
    }
}
