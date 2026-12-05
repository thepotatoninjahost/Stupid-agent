package host.vorv.brain

import org.junit.Assert.assertEquals
import org.junit.Test

/** Code review finding 9: pow(0.0) at x = 0 poisoned the graph with NaN. */
class ValueTest {

    @Test
    fun `pow zero at zero has a zero gradient, not NaN`() {
        val x = Value(0.0)
        val y = x.pow(0.0)

        assertEquals(1.0, y.data, 0.0)
        y.backward()
        assertEquals("x^0 has derivative 0 everywhere", 0.0, x.grad, 0.0)
    }
}
