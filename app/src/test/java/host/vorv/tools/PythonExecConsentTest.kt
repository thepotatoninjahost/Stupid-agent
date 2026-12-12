package host.vorv.tools

import com.google.gson.JsonObject
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * M-8 regression tests (code review, 2026-11): the python_exec consent gate
 * is FAIL-CLOSED under every abnormal path.
 *
 * The bug: `putIfAbsent(taskId, true)` marked the task consented BEFORE the
 * dialog opened — a consent bridge that THREW (UI glitch) left the task
 * marked consented, so the model's plain RETRY skipped the gate entirely and
 * executed the code unconsented. These tests pin the tri-state behavior:
 * an exception, a denial and a cancellation all clean up, and the next call
 * ASKS AGAIN instead of running.
 *
 * Robolectric (plain Application): the deny/failure paths return before any
 * Chaquopy initialization, so no Python runtime is needed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class PythonExecConsentTest {

    private val tool = PythonExecTool(
        appContext = androidx.test.core.app.ApplicationProvider.getApplicationContext(),
    )

    private fun ctx(confirm: (suspend (String) -> Boolean)?) = ToolContext(
        taskId = "pygate", iteration = 1,
        workspaceUri = "content://tree/primary::Vorv", confirm = confirm,
    )

    private fun plan() = JsonObject().apply {
        addProperty("what", "Print a test line.")
        addProperty("why", "Prove the Python sandbox runs.")
        addProperty("touches", "Only the app's Python process; no file or network.")
        addProperty("can_go_wrong", "Nothing: the script only prints.")
        addProperty("proof", "The printed line comes back as output.")
    }

    private val code = JsonObject().apply {
        addProperty("code", "print('hi')")
        add(host.vorv.agent.ConsentPlan.FIELD, plan())
    }

    // The consent map is process-global (#132), so each test starts clean.
    @Before
    fun resetBefore() = tool.resetSharedStateForTest()

    @After
    fun resetAfter() = tool.resetSharedStateForTest()

    @Test
    fun `a throwing consent bridge fails closed and cleans up`() = runBlocking {
        // First call: the bridge itself explodes mid-dialog.
        val r1 = tool.run(code, ctx(confirm = { throw RuntimeException("bridge glitch") }))
        assertFalse(r1.ok)
        assertTrue(
            "must name the failure and the closed gate: ${r1.error}",
            r1.error!!.contains("consent dialog failed") && r1.error!!.contains("fail closed"),
        )
        // A-198: the bridge's own words travel with the FAILED state; the old
        // lossy catch dropped them and turned a crash into a wrong answer.
        assertTrue("must keep the bridge's cause: ${r1.error}", r1.error!!.contains("bridge glitch"))
    }

    @Test
    fun `after a bridge exception the RETRY asks again - never runs unconsented`() = runBlocking {
        // THE M-8 regression: the old code left the task marked consented
        // here, so this second call skipped the dialog and went straight to
        // Python init ("Python init failed: ..." under Robolectric — an
        // EXECUTION attempt). The fixed code re-asks; a deny here proves the
        // gate ran again.
        tool.run(code, ctx(confirm = { throw RuntimeException("bridge glitch") }))
        var askedAgain = 0
        val r2 = tool.run(code, ctx(confirm = { askedAgain++; false }))
        assertTrue("the consent dialog must re-open on retry", askedAgain == 1)
        assertFalse(r2.ok)
        assertTrue("deny is honest: ${r2.error}", r2.error!!.contains("DENIED"))
    }

    @Test
    fun `a denial cleans up so the next call re-asks`() = runBlocking {
        val r1 = tool.run(code, ctx(confirm = { false }))
        assertFalse(r1.ok)
        assertTrue(r1.error!!.contains("DENIED"))
        var asked = 0
        val r2 = tool.run(code, ctx(confirm = { asked++; false }))
        assertTrue(asked == 1)
        assertTrue(r2.error!!.contains("DENIED"))
    }

    /**
     * A-202: only the refusal paths had a case. An explicit ALLOW must pass
     * the gate and reach execution — on this JVM the Python runtime is not
     * available, so the proof is that the failure is the missing runtime, not
     * a consent refusal or a second prompt.
     */
    @Test
    fun `an approved first run passes the gate and reaches Python init`() = runBlocking {
        var asked = 0
        val r = tool.run(code, ctx(confirm = { asked++; true }))
        assertEquals("the dialog is shown once", 1, asked)
        assertFalse(r.ok)
        assertTrue(
            "an approval must not be reported as a refusal: ${r.error}",
            !r.error!!.contains("DENIED") &&
                !r.error!!.contains("fail closed") &&
                !r.error!!.contains("already open"),
        )
        assertTrue(
            "the approved run must reach execution: ${r.error}",
            r.error.isNotBlank(),
        )
    }

    /** A-202: two calls racing the same gate must ask once, not twice. */
    @Test
    fun `a parallel call while the dialog is open fails closed without a second ask`() = runBlocking {
        val gate = kotlinx.coroutines.CompletableDeferred<Boolean>()
        var asked = 0
        val first = async(kotlinx.coroutines.Dispatchers.IO) {
            tool.run(code, ctx(confirm = { asked++; gate.await() }))
        }
        // Wait until the first call owns the ask.
        val deadline = System.currentTimeMillis() + 5_000
        while (asked == 0 && System.currentTimeMillis() < deadline) {
            kotlinx.coroutines.delay(10)
        }
        assertEquals("the first call must open the dialog", 1, asked)

        val second = tool.run(code, ctx(confirm = { asked++; true }))
        assertFalse(second.ok)
        assertTrue("the second call must say the dialog is open: ${second.error}",
            second.error!!.contains("already open"))
        assertEquals("the second call must not open a second dialog", 1, asked)

        gate.complete(false)
        assertFalse("the waiting call is denied once the owner answers", first.await().ok)
    }

    @Test
    fun `no consent bridge at all fails closed without burning the one-shot ask`() = runBlocking {
        val r1 = tool.run(code, ctx(confirm = null))
        assertFalse(r1.ok)
        assertTrue(r1.error!!.contains("fail closed"))
        // The failed ask must not poison the task: a later call with a
        // working bridge still gets to ask (and deny) — not auto-run.
        var asked = 0
        val r2 = tool.run(code, ctx(confirm = { asked++; false }))
        assertTrue(asked == 1)
        assertTrue(r2.error!!.contains("DENIED"))
    }
}
