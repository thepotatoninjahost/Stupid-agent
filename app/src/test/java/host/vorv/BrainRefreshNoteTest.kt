package host.vorv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * A-88: the Brain screen rendered `brainNote` for a failed read, and no success
 * path ever cleared it. A failed read now has its own state, so a refresh can
 * take the error down without erasing a live operation note such as
 * "Training started…".
 *
 * These cases exercise the pure state transitions only. They do not run a
 * ViewModel, a database read or Compose, so they cannot prove the banner's
 * pixels; they prove which state the banner is told to render.
 */
class BrainRefreshNoteTest {

    @Test
    fun `a successful read clears the read error and keeps a live note`() {
        val failed = AgentState(
            brainNote = "Training started on 12 ledger rows.",
            brainReadError = "Could not read the brain: IOException: disk",
        )

        val refreshed = failed.brainReadSucceeded()

        assertNull("the read error is what a success clears", refreshed.brainReadError)
        assertEquals(
            "a live training note is not a read error and must survive",
            "Training started on 12 ledger rows.",
            refreshed.brainNote,
        )
    }

    @Test
    fun `a failed read records its own sentence and does not touch the live note`() {
        val running = AgentState(brainNote = "Training started on 12 ledger rows.")

        val failed = running.brainReadFailed("Could not read the brain: IOException: disk")

        assertEquals("Could not read the brain: IOException: disk", failed.brainReadError)
        assertEquals("Training started on 12 ledger rows.", failed.brainNote)
    }
}
