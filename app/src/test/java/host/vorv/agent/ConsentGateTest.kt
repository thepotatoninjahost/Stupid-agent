package host.vorv.agent

import host.vorv.AgentState
import host.vorv.tools.SessionGrants
import host.vorv.tools.ShellTool
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConsentGateTest {

    private fun gate(timeoutMs: Long = 60_000L): Pair<ConsentGate, MutableStateFlow<AgentState>> {
        val state = MutableStateFlow(AgentState())
        return ConsentGate(state, timeoutMs) to state
    }

    @Test
    fun `allow reaches the tool that asked`() = runTest {
        SessionGrants.resetForTest()
        val (gate, state) = gate()
        val answer = async { gate.request("Vorv wants to write a file. Allow?") }
        runCurrent()

        val pending = state.value.pendingConfirmation ?: error("the question was never shown")
        assertEquals("Vorv wants to write a file. Allow?", pending.message)
        assertFalse("only the shell consent offers the session grant", pending.offerSessionGrant)

        gate.respond(pending.id, true)
        runCurrent()

        assertTrue(answer.await())
        assertNull("the dialog comes down once answered", state.value.pendingConfirmation)
    }

    @Test
    fun `deny reaches the tool that asked`() = runTest {
        val (gate, state) = gate()
        val answer = async { gate.request("Vorv wants to write a file. Allow?") }
        runCurrent()

        gate.respond(state.value.pendingConfirmation!!.id, false)
        runCurrent()

        assertFalse(answer.await())
    }

    @Test
    fun `silence is no and the dialog comes down`() = runTest {
        val (gate, state) = gate(timeoutMs = 5_000L)
        val answer = async { gate.request("Vorv wants to write a file. Allow?") }
        runCurrent()
        assertTrue(state.value.pendingConfirmation != null)

        advanceTimeBy(5_001L)       // virtual time past the timeout
        runCurrent()
        assertFalse("an unanswered question must not act", answer.await())
        assertNull(state.value.pendingConfirmation)
    }

    // A-41: a Boolean said "denied" for both a refusal and a timeout, and the
    // tools told the model the owner refused something they never answered.
    @Test
    fun `a timed-out dialog is NO_ANSWER, not a denial`() = runTest {
        val (gate, state) = gate(timeoutMs = 5_000L)
        val answer = async { gate.requestDecision("Vorv wants to write a file. Allow?") }
        runCurrent()
        assertTrue(state.value.pendingConfirmation != null)

        advanceTimeBy(5_001L)
        runCurrent()

        assertEquals(ConsentDecision.NO_ANSWER, answer.await())
        assertNull(state.value.pendingConfirmation)
    }

    @Test
    fun `the tool bridge prefers the three-state decision`() = runTest {
        val ctx = host.vorv.tools.ToolContext(
            "task", 0, null,
            confirm = { false },
            decide = { ConsentDecision.NO_ANSWER },
        )
        assertEquals(ConsentDecision.NO_ANSWER, ctx.askConsent("Allow?"))
        assertTrue(
            "the sentence must not blame the owner",
            host.vorv.tools.noAnswerText("the command").contains("NOT a refusal"),
        )
    }

    @Test
    fun `an answer to a question that is gone changes nothing`() = runTest {
        val (gate, state) = gate()
        val answer = async { gate.request("Vorv wants to write a file. Allow?") }
        runCurrent()
        val id = state.value.pendingConfirmation!!.id

        gate.respond("some-other-id", true)
        runCurrent()
        assertTrue("the wrong answer must not settle this question", state.value.pendingConfirmation != null)

        gate.respond(id, true)
        runCurrent()
        assertTrue(answer.await())
    }

    /**
     * A-41: silence and a refusal must not be the same answer. The Boolean
     * `request` stays for old callers; the decision tells the truth.
     */
    @Test
    fun `decision separates a refusal from nobody answering`() = runTest {
        val (denyGate, denyState) = gate()
        val denied = async { denyGate.requestDecision("Vorv wants to run a command. Allow?") }
        runCurrent()
        denyGate.respond(denyState.value.pendingConfirmation!!.id, false)
        runCurrent()
        assertEquals(ConsentDecision.DENIED, denied.await())

        val (silentGate, _) = gate(timeoutMs = 1_000L)
        val silent = async { silentGate.requestDecision("Vorv wants to run a command. Allow?") }
        runCurrent()
        advanceTimeBy(1_001L)
        runCurrent()
        assertEquals(ConsentDecision.NO_ANSWER, silent.await())
    }

    /**
     * A-198: a consent bridge that throws is its own state carrying the cause,
     * not an exception out of a tool and not a denial — while a stop mid-dialog
     * is a cancellation and must still propagate.
     */
    @Test
    fun `a throwing bridge becomes a failed decision and a stop still propagates`() = runTest {
        val broken = host.vorv.tools.ToolContext(
            "task", 0, null,
            confirm = { throw IllegalStateException("window gone") },
        )
        val decision = broken.askConsent("Allow?")
        assertTrue("a throw must be a state, not an escape: $decision", decision is ConsentDecision.FAILED)
        assertEquals("window gone", (decision as ConsentDecision.FAILED).reason)

        var cancelled = false
        val stopping = host.vorv.tools.ToolContext(
            "task", 0, null,
            confirm = { throw kotlinx.coroutines.CancellationException("user pressed stop") },
        )
        try {
            stopping.askConsent("Allow?")
        } catch (e: kotlinx.coroutines.CancellationException) {
            cancelled = true
        }
        assertTrue("a stop is not a bridge fault and must not be swallowed", cancelled)
    }

    @Test
    fun `only the shell question offers the session grant`() = runTest {
        SessionGrants.resetForTest()
        val (gate, state) = gate()
        val answer = async {
            gate.request(
                ConsentRequest(
                    plan = ConsentPlan("List a folder.", "See what is there.", "/root only.", "Nothing.", "The listing."),
                    rawLabel = "the exact command",
                    rawDetail = "ls -la",
                    offerSessionGrant = true,
                ),
            )
        }
        runCurrent()
        val pending = state.value.pendingConfirmation!!
        assertTrue(pending.offerSessionGrant)
        assertTrue("the question is the plan", pending.message.startsWith("What I want to do:"))
        assertFalse("the raw command is folded away", pending.message.contains("ls -la"))
        assertEquals("the exact command", pending.rawLabel)
        assertEquals("ls -la", pending.rawDetail)

        gate.respond(pending.id, false)
        runCurrent()
        assertEquals(ConsentDecision.DENIED, answer.await())
    }

    /** docs/RULES.md: no plan means no dialog and no action. */
    @Test
    fun `a question without a plan is refused before it is shown`() = runTest {
        val (gate, state) = gate()
        val decision = gate.request(
            ConsentRequest(
                plan = ConsentPlan("", "why", "touches", "risk", "proof"),
                rawLabel = "the exact command",
                rawDetail = "rm -rf /root",
            ),
        )
        assertEquals(ConsentDecision.UNEXPLAINED, decision)
        assertNull("nothing may be shown", state.value.pendingConfirmation)
    }
}
