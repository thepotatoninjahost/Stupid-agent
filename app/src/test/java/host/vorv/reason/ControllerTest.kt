package host.vorv.reason

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Piece 6: the controller answers only with a proof; otherwise it asks or stops. */
class ControllerTest {

    @Test
    fun `a complete high-confidence proof is answered without a model`() {
        val core = ReasoningCore()
        core.assert(Term.of("spare key", "located-in", "blue box"), EvidenceSource.USER)
        val action = core.decide("Where is the spare key?", WorkingMemory(), Controller.Budget())
        assertTrue(action.toString(), action is Controller.Action.Answer)
        val answer = action as Controller.Action.Answer
        assertTrue(answer.text.contains("blue box"))
        assertTrue(answer.confidence >= Truth.ANSWER_THRESHOLD)
    }

    @Test
    fun `no proof asks the model instead of guessing`() {
        val core = ReasoningCore()
        val action = core.decide("Where is the passport?", WorkingMemory(), Controller.Budget())
        assertTrue(action.toString(), action is Controller.Action.AskModel)
        assertTrue((action as Controller.Action.AskModel).why.contains("no proof"))
    }

    @Test
    fun `low-confidence evidence is not answered`() {
        val core = ReasoningCore()
        core.assert(Term.of("door", "is", "open"), EvidenceSource.MODEL)
        val action = core.decide("What is the door?", WorkingMemory(), Controller.Budget())
        assertTrue(action.toString(), action is Controller.Action.AskModel)
    }

    @Test
    fun `contradictory evidence stops with the reason`() {
        val core = ReasoningCore()
        core.assert(Term.of("flag", "is", "on"), EvidenceSource.USER)
        core.assert(Term.of("flag", "is", "off"), EvidenceSource.USER)
        val action = core.decide("What is the flag?", WorkingMemory(), Controller.Budget())
        assertTrue(action.toString(), action is Controller.Action.Stop)
        assertTrue((action as Controller.Action.Stop).reason.contains("contradictory"))
    }

    @Test
    fun `budgets are constants and exhausted budgets stop`() {
        assertEquals(20, Controller.MAX_MODEL_CALLS)
        assertEquals(40, Controller.MAX_TOOL_CALLS)
        assertEquals(5_000L, Controller.MAX_INFERENCE_MS)
        val core = ReasoningCore()
        val action = core.decide(
            "Where is the key?",
            WorkingMemory(),
            Controller.Budget(modelCalls = 20),
        )
        assertTrue(action.toString(), action is Controller.Action.Stop)
        assertTrue((action as Controller.Action.Stop).reason.contains("budget"))
    }
}
