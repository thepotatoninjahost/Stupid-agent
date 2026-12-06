package host.vorv.tools

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * #144: the step list was unbounded and each step could claim 30 s, so a long
 * plan was cut off by the tool's 180 s timeout half-way through the run rather
 * than refused before anything happened.
 *
 * This goes through the real entry point. The plan gate runs before the
 * accessibility check and before installing, so with no testing service
 * enabled the fix answers with the plan refusal; the old code has no gate and
 * answers with "The user has not enabled 'Vorv app testing' ..." instead, so
 * this case is red on the old code without touching a phone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class NativeTestToolPlanTest {

    private val tool = NativeTestTool(ApplicationProvider.getApplicationContext<Context>())
    private val ctx = ToolContext(taskId = "plan-size", iteration = 1, workspaceUri = null)

    /** [steps] clicks with no timeout: each one runs the default 6 s budget. */
    private fun plan(steps: Int): JsonObject {
        val list = JsonArray()
        repeat(steps) {
            list.add(JsonObject().apply {
                addProperty("op", "click")
                addProperty("text", "Continue")
            })
        }
        return JsonObject().apply {
            addProperty("project", "todo")
            addProperty("apk", "build/app.apk")
            add("steps", list)
        }
    }

    @Test
    fun `a plan that cannot finish is refused before the phone is touched`() = runBlocking {
        val result = tool.run(plan(40), ctx)
        assertFalse(result.ok)
        val error = result.error.orEmpty()
        assertTrue("must be the plan refusal, not a later gate: $error", error.contains("Split"))
        assertTrue("must say nothing was installed: $error", error.contains("nothing was installed"))
    }

    @Test
    fun `a small plan passes the gate and reaches the next honest refusal`() = runBlocking {
        // Three steps fit the phase, so the answer is the accessibility
        // sentence, not a plan refusal. This pins that the gate does not
        // reject ordinary runs.
        val result = tool.run(plan(3), ctx)
        assertFalse(result.ok)
        val error = result.error.orEmpty()
        assertTrue("must reach the accessibility gate: $error", error.contains("Vorv app testing"))
        assertFalse("must not be refused as too long: $error", error.contains("Split"))
    }
}
