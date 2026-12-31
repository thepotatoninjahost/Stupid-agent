package host.vorv.tools

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 0.9.93: `computer_run` with kind=python delegates to `python_exec`, which is
 * consent-gated.
 *
 * The delegated request used to be built from scratch with only `code` and
 * `timeout_ms`, so the plan the model had written never arrived and the
 * permission request was always "unexplained" — every first Python run was
 * refused with "the permission request carried no plan".
 *
 * The plan must be carried through, and a plan that is missing or incomplete
 * must still be refused (fail-closed) rather than silently allowed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class ComputerRunPlanTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val tool = ComputerTool(context, PythonExecTool(context))

    private fun plan() = JsonObject().apply {
        addProperty("what", "Print a number.")
        addProperty("why", "Prove the sandbox runs the code.")
        addProperty("touches", "Only the app's Python process; no file or network.")
        addProperty("can_go_wrong", "Nothing: the script only prints.")
        addProperty("proof", "The printed number comes back as output.")
    }

    @Test
    fun `the delegated python request carries the whole plan`() {
        val input = JsonObject().apply {
            addProperty("kind", "python")
            addProperty("code", "print(1)")
            add("plan", plan())
        }
        val delegated = tool.pythonRequest("print(1)", 10_000L, input)
        val carried = delegated.getAsJsonObject("plan")
        assertTrue("the plan must be carried: $delegated", carried != null)
        assertEquals("Print a number.", carried.get("what").asString)
        assertEquals("Prove the sandbox runs the code.", carried.get("why").asString)
        assertEquals(
            "Only the app's Python process; no file or network.",
            carried.get("touches").asString,
        )
        assertEquals(
            "Nothing: the script only prints.",
            carried.get("can_go_wrong").asString,
        )
        assertEquals(
            "The printed number comes back as output.",
            carried.get("proof").asString,
        )
    }

    @Test
    fun `the delegated request still carries the code and the budget`() {
        val input = JsonObject().apply {
            addProperty("kind", "python")
            addProperty("code", "print(1)")
            add("plan", plan())
        }
        val delegated = tool.pythonRequest("print(1)", 12_345L, input)
        assertEquals("print(1)", delegated.get("code").asString)
        assertEquals(12_345L, delegated.get("timeout_ms").asLong)
    }

    @Test
    fun `a missing plan is not invented`() {
        val input = JsonObject().apply {
            addProperty("kind", "python")
            addProperty("code", "print(1)")
        }
        val delegated = tool.pythonRequest("print(1)", 10_000L, input)
        assertFalse(
            "a request with no plan must stay unconsented: $delegated",
            delegated.has("plan"),
        )
    }

    @Test
    fun `an incomplete plan is not carried`() {
        val incomplete = plan().apply { remove("proof") }
        val input = JsonObject().apply {
            addProperty("kind", "python")
            addProperty("code", "print(1)")
            add("plan", incomplete)
        }
        val delegated = tool.pythonRequest("print(1)", 10_000L, input)
        assertFalse(
            "a plan with a blank line must still be refused: $delegated",
            delegated.has("plan"),
        )
    }

    /**
     * The schema must publish the plan, or the model cannot write one and the
     * delegated call can never be explained.
     */
    @Test
    fun `the schema publishes the plan field`() {
        val properties = tool.schema().getAsJsonObject("properties")
        assertTrue(
            "computer_run must publish the plan: ${tool.schema()}",
            properties.has("plan"),
        )
    }
}
