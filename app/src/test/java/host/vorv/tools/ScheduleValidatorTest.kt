package host.vorv.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScheduleValidatorTest {

    @Test fun `valid minutes pass`() {
        assertNull(ScheduleValidator.checkMinutes(1.0))
        assertNull(ScheduleValidator.checkMinutes(5.0))
        assertNull(ScheduleValidator.checkMinutes(60.0))
        assertNull(ScheduleValidator.checkMinutes(10080.0)) // exactly 7 days
    }

    @Test fun `below one minute refused`() {
        assertNotNull(ScheduleValidator.checkMinutes(0.5))
        assertNotNull(ScheduleValidator.checkMinutes(0.0))
        assertNotNull(ScheduleValidator.checkMinutes(-5.0))
    }

    @Test fun `above seven days refused`() {
        assertNotNull(ScheduleValidator.checkMinutes(10081.0))
        assertNotNull(ScheduleValidator.checkMinutes(1e10))
    }

    /**
     * A-205: the exact sentences were unpinned, and the two infinities take
     * different branches from NaN. These assertions make the current behaviour
     * explicit; if finiteness is checked first, all three say "finite".
     */
    @Test fun `non finite refused with the sentence the model reads`() {
        assertEquals(
            "minutes must be a finite number",
            ScheduleValidator.checkMinutes(Double.NaN),
        )
        assertEquals(
            "refusing to schedule more than 7 days out (Infinity minutes) — " +
                "use a calendar app for long-term reminders",
            ScheduleValidator.checkMinutes(Double.POSITIVE_INFINITY),
        )
        assertEquals(
            "minutes must be >= 1 (got -Infinity)",
            ScheduleValidator.checkMinutes(Double.NEGATIVE_INFINITY),
        )
    }

    @Test fun `every refusal is a sentence, not a bare code`() {
        assertTrue(ScheduleValidator.checkMinutes(0.5)!!.contains("minutes must be"))
        assertTrue(ScheduleValidator.checkMinutes(10081.0)!!.contains("7 days"))
    }
}
