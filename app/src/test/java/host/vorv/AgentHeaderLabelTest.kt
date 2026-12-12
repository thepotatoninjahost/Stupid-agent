package host.vorv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * A-267 — a provider swap must stay visible in the header for the rest of its
 * turn.
 *
 * The bug was that the brain-facts refresh after the failover recomputed the
 * chosen provider's label and wrote it over the notice, so the header went
 * back to claiming the chosen provider answered after one more LLM step.
 */
class AgentHeaderLabelTest {

    private val notice = failoverNotice("OpenRouter")

    @Test
    fun `a facts refresh keeps the notice of the provider that answered`() {
        val duringTurn = AgentState().copy(
            currentLlmLabel = notice,
            failoverLabel = notice,
        )
        val refreshed = duringTurn.withResolvedLlmLabel("qwen/qwen3-coder (cloud)")
        assertEquals(notice, refreshed.currentLlmLabel)
        assertEquals(notice, refreshed.failoverLabel)
    }

    @Test
    fun `every further step of the turn keeps the notice too`() {
        val afterFirst = AgentState()
            .copy(currentLlmLabel = notice, failoverLabel = notice)
            .withResolvedLlmLabel("qwen/qwen3-coder (cloud)")
        val afterSecond = afterFirst.withResolvedLlmLabel("deepseek-chat (cloud)")
        assertEquals(notice, afterSecond.currentLlmLabel)
    }

    @Test
    fun `a refresh with no failover names the resolved provider`() {
        val refreshed = AgentState().withResolvedLlmLabel("qwen/qwen3-coder (cloud)")
        assertEquals("qwen/qwen3-coder (cloud)", refreshed.currentLlmLabel)
        assertNull(refreshed.failoverLabel)
    }

    @Test
    fun `a new turn clears the notice so the chosen provider is named again`() {
        val nextTurn = AgentState()
            .copy(currentLlmLabel = notice, failoverLabel = notice)
            .copy(failoverLabel = null) // send() and the boot kickoff do this
            .withResolvedLlmLabel("OpenRouter (cloud)")
        assertEquals("OpenRouter (cloud)", nextTurn.currentLlmLabel)
    }

    @Test
    fun `the notice names the provider that answered and says why`() {
        assertEquals(
            "OpenRouter (cloud) — your chosen provider did not answer",
            notice,
        )
    }
}
