package host.vorv.reason

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Piece 1 (docs/PLAN-REASONING-CORE.md §4.1): evidence counts, frequency and
 * confidence. A single strong source is evidence, not certainty; two
 * independent sources raise confidence; revision never overwrites.
 */
class TruthTest {

    @Test
    fun `a single strong source gives the documented confidence`() {
        val t = Truth().revise(0.9)
        assertEquals(3.6, t.positive, 1e-9)
        assertEquals(0.0, t.negative, 1e-9)
        assertEquals(1.0, t.frequency, 1e-9)
        assertEquals(3.6 / 4.6, t.confidence, 1e-9)
    }

    @Test
    fun `two independent strong sources raise confidence`() {
        val once = Truth().revise(0.9)
        val twice = once.revise(0.9)
        assertEquals(7.2, twice.positive, 1e-9)
        assertEquals(7.2 / 8.2, twice.confidence, 1e-9)
        assertTrue(twice.confidence > once.confidence)
    }

    @Test
    fun `positive and negative evidence produce contradiction and frequency`() {
        val t = Truth().revise(0.6).revise(0.6, negated = true)
        assertEquals(2.4, t.positive, 1e-9)
        assertEquals(2.4, t.negative, 1e-9)
        assertEquals(0.5, t.frequency, 1e-9)
        assertEquals(4.8 / 5.8, t.confidence, 1e-9)
        assertTrue(t.isContradictory)
    }

    @Test
    fun `no evidence is unknown, not false`() {
        val t = Truth()
        assertEquals(0.0, t.frequency, 0.0)
        assertEquals(0.0, t.confidence, 0.0)
        assertFalse(t.isContradictory)
    }

    @Test
    fun `a weak single source sits below the answer threshold`() {
        val model = Truth().revise(0.2)
        assertTrue(model.confidence < Truth.ANSWER_THRESHOLD)
        val user = Truth().revise(0.6)
        assertTrue(user.confidence >= Truth.ANSWER_THRESHOLD)
    }
}
