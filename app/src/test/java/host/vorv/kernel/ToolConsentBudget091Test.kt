package host.vorv.kernel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 0.9.91: a tool that waits for the owner is not cut off by the dialog's
 * own wall.
 *
 * Both used to be 60 s. The tool's timeout fired FIRST — so the owner saw
 * "timed out after 60000ms" instead of the honest "nobody answered the
 * dialog", and the work was left half done and unexplained.
 *
 * The tool's budget is now always longer than the consent dialog's window.
 */
class ToolConsentBudget091Test {

    @Test
    fun `a tool with a consent bridge is given more than the dialog's window`() {
        val budget = ToolExecutor.budgetMsFor(
            toolTimeoutMs = 60_000L,
            hasConsentBridge = true,
        )
        assertTrue(
            "the tool's wall must outlast the dialog: $budget",
            budget > ToolExecutor.CONSENT_WINDOW_MS,
        )
        assertEquals(
            ToolExecutor.CONSENT_WINDOW_MS + ToolExecutor.CONSENT_MARGIN_MS,
            budget,
        )
    }

    @Test
    fun `a tool without a consent bridge keeps its own wall`() {
        assertEquals(
            5_000L,
            ToolExecutor.budgetMsFor(toolTimeoutMs = 5_000L, hasConsentBridge = false),
        )
    }

    @Test
    fun `a tool with a longer wall of its own keeps it`() {
        val budget = ToolExecutor.budgetMsFor(
            toolTimeoutMs = 120_000L,
            hasConsentBridge = true,
        )
        assertEquals(120_000L, budget)
    }
}
