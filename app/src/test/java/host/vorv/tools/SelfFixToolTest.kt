package host.vorv.tools

import com.google.gson.JsonObject
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * SelfFixTool validation tests (v0.6.8 general-scope self-healing).
 *
 * The happy path needs the on-device model + the forge toolchain and is exercised on a
 * real device; these tests pin the FAIL-CLOSED contract: no consent bridge,
 * vague problems, no workspace — every path returns an honest error and
 * changes nothing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class SelfFixToolTest {

    private val tool = SelfFixTool(
        appContext = androidx.test.core.app.ApplicationProvider.getApplicationContext(),
    )

    private fun ctx(
        confirm: (suspend (String) -> Boolean)? = null,
        workspaceUri: String? = null,
    ) = ToolContext(
        taskId = "t1", iteration = 1,
        workspaceUri = workspaceUri, confirm = confirm,
    )

    @Test
    fun `no consent bridge means fail closed`() = runBlocking {
        val r = tool.run(
            JsonObject().apply { addProperty("problem", "NotifyTool crashes when the title is empty") },
            ctx(confirm = null, workspaceUri = "content://tree/primary::Vorv"),
        )
        assertFalse(r.ok)
        assertTrue(r.error!!.contains("consent"))
    }

    @Test
    fun `a vague problem is refused`() = runBlocking {
        val r = tool.run(
            JsonObject().apply { addProperty("problem", "fix it") },
            ctx(confirm = { true }, workspaceUri = "content://tree/primary::Vorv"),
        )
        assertFalse(r.ok)
        assertTrue(r.error!!.contains("vague"))
    }

    @Test
    fun `no workspace does not block a self-fix`() = runBlocking {
        val r = tool.run(
            JsonObject().apply {
                addProperty("problem", "NotifyTool crashes when the title is empty")
                add("steps", com.google.gson.JsonArray().apply {
                    add(JsonObject().apply {
                        addProperty("target_class", "host.vorv.tools.NotifyTool")
                        addProperty("change", "Guard the title against empty strings.")
                    })
                })
                // The owner's five lines: required before anything else runs.
                add("plan", JsonObject().apply {
                    addProperty("what", "Stop the notification tool crashing on an empty title.")
                    addProperty("why", "A crash loses the reminder the owner asked for.")
                    addProperty("touches", "Only host.vorv.tools.NotifyTool.")
                    addProperty("can_go_wrong", "The patch may not keep the public API and is then rejected.")
                    addProperty("proof", "The app starts and a notification with no title is posted.")
                })
            },
            ctx(confirm = { true }, workspaceUri = null),
        )
        assertFalse(r.ok)
        assertTrue(
            "the compile runs in app-private storage, so no granted folder is needed: ${r.error}",
            !r.error!!.contains("workspace"),
        )
        assertTrue(
            "it must fail on the thing that is really missing, not on a folder: ${r.error}",
            r.error!!.contains("model") || r.error!!.contains("Model") ||
                r.error!!.contains("provider") || r.error!!.contains("Safe mode"),
        )
    }

    @Test
    fun `schema requires the problem field`() {
        val schema = tool.schema()
        assertTrue(schema.get("required").asJsonArray.toString().contains("problem"))
        assertTrue(schema.toString().contains("steps"))
        assertTrue(schema.toString().contains("target_class"))
    }

    @Test
    fun `a fix with no named class is refused as no plan`() = runBlocking {
        val r = tool.run(
            JsonObject().apply { addProperty("problem", "NotifyTool crashes when the title is empty") },
            ctx(confirm = { true }, workspaceUri = "content://tree/primary::Vorv"),
        )
        assertFalse(r.ok)
        assertTrue(r.error!!.contains("No plan"))
        assertFalse("nothing may be generated from an unnamed plan", r.output.contains("APPROVED"))
    }

    @Test
    fun `a plan naming a class outside the dispatch surface is refused`() {
        val input = JsonObject().apply {
            addProperty("problem", "The launcher icon is the wrong shade of yellow")
            add("steps", com.google.gson.JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("target_class", "host.vorv.ui.screen.HomeScreen")
                    addProperty("change", "Use the other yellow.")
                })
            })
        }
        val (steps, error) = tool.parseSteps(input, "The launcher icon is the wrong shade of yellow")
        assertTrue(steps == null)
        assertTrue(error!!.contains("cannot be patched"))
    }

    @Test
    fun `a plan step has to say what changes`() {
        val input = JsonObject().apply {
            addProperty("problem", "NotifyTool crashes when the title is empty")
            add("steps", com.google.gson.JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("target_class", "host.vorv.tools.NotifyTool")
                    addProperty("change", "fix")
                })
            })
        }
        val (steps, error) = tool.parseSteps(input, "NotifyTool crashes when the title is empty")
        assertTrue(steps == null)
        assertTrue(error!!.contains("does not say what changes"))
    }

    @Test
    fun `a valid plan keeps every step and its text`() {
        val input = JsonObject().apply {
            addProperty("problem", "NotifyTool crashes when the title is empty")
            add("steps", com.google.gson.JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("target_class", "host.vorv.tools.NotifyTool")
                    addProperty("change", "Guard the title against empty strings.")
                })
                add(JsonObject().apply {
                    addProperty("target_class", "host.vorv.tools.ScheduleTool")
                    addProperty("change", "Keep entries whose time is midnight.")
                })
            })
        }
        val (steps, error) = tool.parseSteps(input, "NotifyTool crashes when the title is empty")
        assertTrue(error == null)
        assertTrue(steps!!.size == 2)
        assertTrue(steps[0].change == "Guard the title against empty strings.")
        assertTrue(steps[1].targetClass == "host.vorv.tools.ScheduleTool")
    }

    // ------------------------------------------------ A-206: unexercised branches

    private fun plan(vararg pairs: Pair<String, String>): JsonObject = JsonObject().apply {
        addProperty("problem", "A problem that needs a change in more than one place")
        add("steps", com.google.gson.JsonArray().apply {
            pairs.forEach { (cls, change) ->
                add(JsonObject().apply {
                    addProperty("target_class", cls)
                    addProperty("change", change)
                })
            }
        })
    }

    @Test
    fun `a step that is not an object is refused, not thrown at`() {
        val input = JsonObject().apply {
            addProperty("problem", "A problem that needs a change")
            add("steps", com.google.gson.JsonArray().apply { add("not an object") })
        }
        val (steps, error) = tool.parseSteps(input, "A problem that needs a change")
        assertTrue(steps == null)
        assertTrue(error!!.contains("not an object"))
    }

    @Test
    fun `more than three steps is refused`() {
        val (steps, error) = tool.parseSteps(
            plan(
                "host.vorv.tools.NotifyTool" to "Change the first class here.",
                "host.vorv.tools.ShellTool" to "Change the second class here.",
                "host.vorv.tools.ScheduleTool" to "Change the third class here.",
                "host.vorv.tools.CrashLogsTool" to "Change the fourth class here.",
            ),
            "A problem that needs a change",
        )
        assertTrue(steps == null)
        assertTrue(error!!.contains("at most 3"))
    }

    @Test
    fun `the same class twice is refused`() {
        val (steps, error) = tool.parseSteps(
            plan(
                "host.vorv.tools.NotifyTool" to "Change the title handling.",
                "host.vorv.tools.NotifyTool" to "Change the body handling.",
            ),
            "A problem that needs a change",
        )
        assertTrue(steps == null)
        assertTrue(error!!.contains("more than one step"))
    }

    @Test
    fun `the single-class shortcut caps the change at 400 chars`() {
        val longProblem = "x".repeat(500)
        val input = JsonObject().apply {
            addProperty("problem", longProblem)
            addProperty("target_class", "host.vorv.tools.NotifyTool")
        }
        val (steps, error) = tool.parseSteps(input, longProblem)
        assertTrue(error == null)
        assertTrue(steps!!.size == 1)
        assertTrue("the cap must hold", steps[0].change.length == 400)
    }

    @Test
    fun `seven characters is too short and eight is accepted`() {
        val seven = plan("host.vorv.tools.NotifyTool" to "1234567")
        val (short, shortError) = tool.parseSteps(seven, "A problem that needs a change")
        assertTrue(short == null)
        assertTrue(shortError!!.contains("does not say what changes"))

        val eight = plan("host.vorv.tools.NotifyTool" to "12345678")
        val (ok, okError) = tool.parseSteps(eight, "A problem that needs a change")
        assertTrue(okError == null)
        assertTrue(ok!!.size == 1)
    }
}
