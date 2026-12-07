package host.vorv.ui.screen

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * #202: `(xp % 100) / 100f` drew an empty bar at exactly 100/200/... XP, the
 * moment a level was reached. A whole level is full; the remainder fills the
 * next one.
 */
class MemoryXpProgressTest {

    @Test
    fun `a level boundary is full, not empty`() {
        assertEquals(1f, xpProgress(100), 0f)
        assertEquals(1f, xpProgress(200), 0f)
    }

    @Test
    fun `partial progress stays partial`() {
        assertEquals(0.5f, xpProgress(150), 0f)
        assertEquals(0.01f, xpProgress(1), 0f)
        assertEquals(0f, xpProgress(0), 0f)
        // A-43: the displayed level comes from the same 100-XP step, not from
        // the stored field that nothing ever writes.
        assertEquals(1, skillLevel(0))
        assertEquals(1, skillLevel(99))
        assertEquals(2, skillLevel(100))
        assertEquals(3, skillLevel(250))
    }
}
