package host.vorv.tools

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonObject
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 0.9.96: `self_fix` said "this class cannot be patched" and stopped.
 *
 * That reads as "Vorv cannot fix itself", and it is not true. A class with
 * no dispatch point cannot be hot-patched AT RUNTIME — but it can be changed
 * permanently, which is what `self_update` is for: read the file, push the
 * complete changed file, wait for the build, install the new Vorv.
 *
 * So the refusal must name the way out, and the tool must not pretend the
 * work is done.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class SelfFixSelfUpdateRoute096Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val tool = SelfFixTool(appContext = context)

    private fun steps(vararg classes: String) = JsonObject().apply {
        addProperty("problem", "The launcher icon is the wrong shade of yellow")
        add("steps", com.google.gson.JsonArray().apply {
            classes.forEach { cls ->
                add(JsonObject().apply {
                    addProperty("target_class", cls)
                    addProperty("change", "Use the other yellow.")
                })
            }
        })
    }

    @Test
    fun `a class with no dispatch point is routed to self_update`() {
        val (parsed, error) = tool.parseSteps(
            steps("host.vorv.ui.screen.ChatScreen"),
            "The launcher icon is the wrong shade of yellow",
        )
        assertTrue("the plan must not be accepted: $parsed", parsed == null)
        assertTrue("the refusal must be there: $error", error != null)
        val text = error!!
        assertTrue(
            "the refusal must name the permanent route: $text",
            text.contains("self_update"),
        )
        assertTrue(
            "the route must be spelled out step by step: $text",
            text.contains("read_source") && text.contains("push") &&
                text.contains("check") && text.contains("install"),
        )
        assertTrue(
            "it must say the fix is still possible: $text",
            text.contains("does NOT mean Vorv cannot fix this"),
        )
    }

    @Test
    fun `a dispatchable class is still patched in place`() {
        val (parsed, error) = tool.parseSteps(
            steps("host.vorv.tools.NotifyTool"),
            "The launcher icon is the wrong shade of yellow",
        )
        assertTrue("a dispatchable class must be accepted: $error", error == null)
        assertTrue(parsed!!.size == 1)
    }

    @Test
    fun `nothing is patched when the class has no dispatch point`() = runBlocking {
        val r = tool.run(
            steps("host.vorv.ui.screen.ChatScreen"),
            ToolContext(
                taskId = "t1", iteration = 1, workspaceUri = null,
                confirm = { true },
            ),
        )
        assertFalse("no patch may be applied: ${r.output}", r.ok)
        assertTrue(
            "the failure must point at self_update: ${r.error}",
            r.error!!.contains("self_update"),
        )
    }
}
