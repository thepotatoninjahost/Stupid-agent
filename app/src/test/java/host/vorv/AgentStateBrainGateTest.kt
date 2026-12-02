package host.vorv

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A-270 — the Brain screen's buttons read one rule over two separate states.
 * A trip to the tab refreshes the run log; before this rule that refresh
 * recomputed the flag an import was using, so Import and Train came back
 * enabled while a GPU bundle was still being copied and graded.
 */
class AgentStateBrainGateTest {

    @Test
    fun `an import blocks both long operations`() {
        val importing = AgentState(ledgerRows = 12, brainImporting = true)
        assertFalse(importing.canImportBrainZip)
        assertFalse(importing.canTrainBrain)
    }

    @Test
    fun `an idle brain with rows can do either`() {
        val idle = AgentState(ledgerRows = 12)
        assertTrue(idle.canImportBrainZip)
        assertTrue(idle.canTrainBrain)
    }

    @Test
    fun `a training run blocks a second import`() {
        val training = AgentState(ledgerRows = 12, brainBusy = true)
        assertFalse(training.canImportBrainZip)
        assertFalse(training.canTrainBrain)
    }

    @Test
    fun `an empty ledger still cannot train`() {
        assertFalse(AgentState(ledgerRows = 0).canTrainBrain)
        assertTrue(AgentState(ledgerRows = 0).canImportBrainZip)
    }
}
