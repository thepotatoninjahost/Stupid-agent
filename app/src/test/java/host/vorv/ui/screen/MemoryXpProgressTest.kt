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
    }
}
