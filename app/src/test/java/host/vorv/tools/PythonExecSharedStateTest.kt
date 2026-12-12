package host.vorv.tools

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonObject
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * #132: `started`, the run mutex and the consent map were per INSTANCE, while
 * the Python interpreter and its sys.stdout are process-global. ComputerTool
 * creates a fresh PythonExecTool on every computer_run, so two of those
 * instances could run two scripts at once in the one interpreter and re-asked
 * for consent the task had already granted — contradicting the tool's own
 * "one interpreter, one gate" contract.
 *
 * Robolectric: the refusal after the gate happens before Chaquopy starts, so
 * no Python runtime is needed here.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class PythonExecSharedStateTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val code = JsonObject().apply {
        addProperty("code", "print(1)")
        add("plan", JsonObject().apply {
            addProperty("what", "Print one number.")
            addProperty("why", "Prove the one interpreter answers.")
            addProperty("touches", "Only the app's Python process.")
            addProperty("can_go_wrong", "Nothing: it only prints.")
            addProperty("proof", "The number comes back as output.")
        })
    }

    private fun ctx(taskId: String, confirm: suspend (String) -> Boolean) = ToolContext(
        taskId = taskId, iteration = 1, workspaceUri = null, confirm = confirm,
    )

    @Before
    fun resetBefore() = PythonExecTool(context).resetSharedStateForTest()

    @After
    fun resetAfter() = PythonExecTool(context).resetSharedStateForTest()

    @Test
    fun `every instance shares the one interpreter state and the one consent gate`() = runBlocking {
        val first = PythonExecTool(context)
        val second = PythonExecTool(context)

        // There is one interpreter, so a leaked run poisons all of them.
        first.markRunawayForTest()
        assertTrue(
            "a second instance must see the runaway interpreter, not start a script beside it",
            second.isRunawayForTest(),
        )

        var asked = 0
        val granted: suspend (String) -> Boolean = { asked++; true }
        val r1 = first.run(code, ctx("shared-task", granted))
        assertTrue("first run: ${r1.error}", r1.error!!.contains("still executing"))
        val r2 = second.run(code, ctx("shared-task", granted))
        assertTrue("second run: ${r2.error}", r2.error!!.contains("still executing"))
        assertEquals(
            "the same task must not be asked twice across instances of the one interpreter",
            1, asked,
        )
    }
}
