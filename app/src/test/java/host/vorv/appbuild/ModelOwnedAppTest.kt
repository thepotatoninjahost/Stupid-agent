package host.vorv.appbuild

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Order 11: the live model writes the whole app itself. The plan it makes
 * lists Main.kt, every other class it will write, and every screen layout.
 * App code writes only the build plumbing (manifest, base resources, icon),
 * never the app's classes or its layouts.
 *
 * These tests fail on the old code: parse had no model-owned route, the plan
 * schema asked for a ledger example, app code wrote Main.kt and the layouts,
 * and plans were capped at eight screens.
 */
class ModelOwnedAppTest {

    private val planJson = """
        {"name":"Habit Tracker","slug":"habit_tracker","screens":[
          {"id":"home","title":"Today","role":"home"},
          {"id":"habits","title":"Habits","role":"list","filter":"habit"},
          {"id":"log","title":"Log Habit","role":"add"},
          {"id":"edit","title":"Edit Habit","role":"edit"},
          {"id":"progress","title":"Progress","role":"report"}],
         "data_fields":["kind","name","count","note"],
         "files":["Main.kt","Store.kt","HabitsActivity.kt","LogActivity.kt","EditActivity.kt",
                  "ProgressActivity.kt","res/layout/activity_home.xml","res/layout/activity_habits.xml",
                  "res/layout/activity_log.xml","res/layout/activity_edit.xml",
                  "res/layout/activity_progress.xml"]}
    """.trimIndent()

    @Test
    fun `a model-owned plan with Main kt and every layout is accepted`() {
        val result = AppPlan.parse(planJson, requireRoles = true, allowModelFiles = true, requireModelOwned = true)
        assertTrue("expected Ok, got $result", result is AppPlan.Result.Ok)
        val plan = (result as AppPlan.Result.Ok).plan
        assertTrue("the plan must take the model-owned route", plan.modelOwned)
        assertEquals(11, plan.files.size)
        val again = AppPlan.parse(plan.json(), allowModelFiles = true)
        assertTrue("the saved plan must parse back: $again", again is AppPlan.Result.Ok)
    }

    @Test
    fun `a model-owned plan without Main kt or without a screen layout is refused`() {
        val noMain = planJson.replace("\"Main.kt\",", "")
        val r1 = AppPlan.parse(noMain, allowModelFiles = true, requireModelOwned = true)
        assertTrue("a plan without Main.kt must be refused", r1 is AppPlan.Result.Bad)
        assertTrue((r1 as AppPlan.Result.Bad).reason.contains("Main.kt"))
        val noLayout = planJson.replace("\"res/layout/activity_progress.xml\"", "\"Extra.kt\"")
        val r2 = AppPlan.parse(noLayout, allowModelFiles = true, requireModelOwned = true)
        assertTrue("a plan without a screen layout must be refused", r2 is AppPlan.Result.Bad)
        assertTrue((r2 as AppPlan.Result.Bad).reason.contains("activity_progress.xml"))
    }

    @Test
    fun `app code writes no class and no layout for a model-owned plan`() {
        val plan = (AppPlan.parse(planJson, allowModelFiles = true) as AppPlan.Result.Ok).plan
        val files = AppScaffold.plumbingFiles(plan, AppIdentity.Identity("host.vorv.app.habit_tracker", "Habit Tracker"))
            .map { it.name }
        assertFalse("Main.kt must be the model's file, not app code", "Main.kt" in files)
        assertFalse("Store.kt must be the model's file, not app code", "Store.kt" in files)
        assertTrue("no screen layout may come from app code", files.none { it.startsWith("res/layout/activity_") })
        assertTrue("no activity class may come from app code", files.none { it.endsWith("Activity.kt") })
        assertTrue("the manifest is still build plumbing", "AndroidManifest.xml" in files)
        assertTrue("base resources are still build plumbing", "res/values/colors.xml" in files)
    }

    @Test
    fun `every model-owned file gets its own model step including Main kt and layouts`() {
        val plan = (AppPlan.parse(planJson, allowModelFiles = true) as AppPlan.Result.Ok).plan
        val steps = JobSteps.forPlan(plan)
        val fileSteps = steps.filter { it.id.startsWith("file:") }.map { it.id.removePrefix("file:") }
        assertEquals(plan.files, fileSteps)
        assertTrue("no canned screen step", steps.none { it.id.startsWith("screen:") })
        assertTrue("no canned content step", steps.none { it.id.startsWith("content:") })
        assertEquals("test", steps.last().id)
    }

    @Test
    fun `the plan schema forbids money apps and asks for the whole app`() {
        val schema = AppPlan.schemaText()
        assertTrue(schema.contains("forbids money-management", ignoreCase = true))
        assertFalse("no ledger example in the schema", schema.contains("\"income\""))
        assertFalse("no ledger example in the schema", schema.contains("Income"))
        assertTrue("the schema names Main.kt as the model's file", schema.contains("Main.kt"))
    }
}
