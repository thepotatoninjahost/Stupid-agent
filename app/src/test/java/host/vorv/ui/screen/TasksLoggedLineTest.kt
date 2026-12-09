package host.vorv.ui.screen

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The phone screenshot at 11:37 said "1 tasks logged". A count of one takes
 * the singular word; the old line always used the plural.
 */
class TasksLoggedLineTest {

    @Test
    fun `one task is singular`() {
        val line = tasksLoggedLine(1)
        assertTrue("was: $line", line.startsWith("1 task logged"))
        assertFalse("was: $line", line.startsWith("1 tasks"))
    }

    @Test
    fun `several tasks are plural`() {
        assertTrue(tasksLoggedLine(4).startsWith("4 tasks logged"))
    }
}
