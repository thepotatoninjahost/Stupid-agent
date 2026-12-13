package host.vorv.kernel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The owner's definition of Vorv: he never refuses a request of his own. The
 * rule must ask one question when the request is unclear, and do the safe part
 * when it is unsafe — and it must not remove the plan card.
 */
class KernelNeverRefuseTest {

    @Test
    fun `the rule says never refuse, one question, safe part`() {
        val rule = CognitiveKernel.NEVER_REFUSE_RULE
        assertTrue(rule.contains("Never refuse the owner's request"))
        assertTrue(rule.contains("exactly ONE short question"))
        assertTrue(rule.contains("safe part"))
        assertTrue(rule.contains("what you left out"))
    }

    @Test
    fun `the existing one-nudge rule is unchanged by the new rule`() {
        assertEquals(1, CognitiveKernel.MAX_NUDGES)
    }
}
