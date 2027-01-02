package host.vorv.agent

import com.google.gson.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 0.9.96: `computer_run` with kind=python failed plan validation.
 *
 * `can_go_wrong` is the ONLY multi-word key in the five-line plan, so it is
 * the one a model gets wrong by casing: `canGoWrong`. Every other key is a
 * single word and cannot be mis-spelled that way. The old parser rejected the
 * WHOLE plan when the line was spelled that way, so the permission request
 * carried no plan at all — which is what the owner saw as "plan validation
 * failing, Python execution blocked".
 */
class ConsentPlanCamel096Test {

    private fun plan(key: String) = JsonObject().apply {
        addProperty("what", "Print a number.")
        addProperty("why", "Prove the sandbox runs the code.")
        addProperty("touches", "Only the app's Python process.")
        addProperty(key, "Nothing: the script only prints.")
        addProperty("proof", "The printed number comes back as output.")
    }

    @Test
    fun `the snake case line is read`() {
        val parsed = ConsentPlan.parse(plan("can_go_wrong"))
        assertNotNull("the plan must be complete: $parsed", parsed)
        assertEquals("Nothing: the script only prints.", parsed!!.canGoWrong)
    }

    @Test
    fun `the camel case line is the same line`() {
        val parsed = ConsentPlan.parse(plan("canGoWrong"))
        assertNotNull("the camel spelling must not throw the plan away: $parsed", parsed)
        assertEquals("Nothing: the script only prints.", parsed!!.canGoWrong)
    }

    @Test
    fun `a missing line still makes the plan incomplete`() {
        val incomplete = plan("can_go_wrong").apply { remove("proof") }
        assertNull("an incomplete plan must still be refused", ConsentPlan.parse(incomplete))
    }

    @Test
    fun `a blank line still makes the plan incomplete`() {
        val blank = plan("can_go_wrong").apply { addProperty("can_go_wrong", "  ") }
        assertNull("a blank line must still be refused", ConsentPlan.parse(blank))
    }
}
