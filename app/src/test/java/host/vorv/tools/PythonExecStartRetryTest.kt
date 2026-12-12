package host.vorv.tools

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonObject
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * #133: the old code set `started = true` BEFORE calling Python.start. When
 * the start failed (no native runtime, a broken install), every later call
 * skipped the start and died in Python.getInstance() — python_exec stayed
 * broken for the life of the process instead of retrying.
 *
 * Robolectric has no Chaquopy native runtime, so Python.start fails here with
 * an ordinary exception; that is exactly the failure under test.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class PythonExecStartRetryTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun resetBefore() = PythonExecTool(context).resetSharedStateForTest()

    @After
    fun resetAfter() = PythonExecTool(context).resetSharedStateForTest()

    @Test
    fun `a failed interpreter start is retried on the next call`() = runBlocking {
        val tool = PythonExecTool(context)
        var asked = 0
        val ctx = ToolContext(
            taskId = "pyretry", iteration = 1, workspaceUri = null,
            confirm = { asked++; true },
        )
        val code = JsonObject().apply {
            addProperty("code", "print(1)")
            add("plan", JsonObject().apply {
                addProperty("what", "Print one number.")
                addProperty("why", "Prove the interpreter starts.")
                addProperty("touches", "Only the app's Python process.")
                addProperty("can_go_wrong", "Nothing: it only prints.")
                addProperty("proof", "The number comes back as output.")
            })
        }

        val first = tool.run(code, ctx)
        assertFalse(first.ok)
        assertTrue(
            "the first call must report the start failure: ${first.error}",
            first.error!!.contains("Python init failed"),
        )

        val second = tool.run(code, ctx)
        assertFalse(second.ok)
        assertTrue(
            "the second call must RETRY the start, not reuse a memory of one: ${second.error}",
            second.error!!.contains("Python init failed"),
        )
        assertEquals("consent was granted for this task; it must not be asked again", 1, asked)
    }
}
