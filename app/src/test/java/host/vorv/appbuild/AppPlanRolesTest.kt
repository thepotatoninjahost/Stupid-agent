package host.vorv.appbuild

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Order 9: a large real app needs more than one global form. The plan can now
 * name a role for each screen and a filter for a list screen, and it may list
 * one file per screen plus Screens.kt (nine files for eight screens).
 */
class AppPlanRolesTest {

    private fun workoutJson(): String = """
        {"name":"Workout Tracker","slug":"workout_tracker","screens":[
          {"id":"home","title":"Workouts","role":"home"},
          {"id":"exercises","title":"Exercises","role":"list","filter":"exercise"},
          {"id":"sessions","title":"Sessions","role":"list","filter":"session"},
          {"id":"goals","title":"Goals","role":"list","filter":"goal"},
          {"id":"plans","title":"Plans","role":"list","filter":"plan"},
          {"id":"add","title":"Log Session","role":"add"},
          {"id":"edit","title":"Edit Exercise","role":"edit"},
          {"id":"report","title":"Progress","role":"report"}],
         "data_fields":["kind","name","sets","reps","weight","date"],
         "files":["Screens.kt","res/layout/activity_home.xml","res/layout/activity_exercises.xml",
                  "res/layout/activity_sessions.xml","res/layout/activity_goals.xml",
                  "res/layout/activity_plans.xml","res/layout/activity_add.xml",
                  "res/layout/activity_edit.xml","res/layout/activity_report.xml"]}
    """.trimIndent()

    @Test
    fun `an eight screen plan with roles is accepted and keeps every role`() {
        val result = AppPlan.parse(workoutJson(), requireRoles = true)
        assertTrue("expected Ok, got $result", result is AppPlan.Result.Ok)
        val plan = (result as AppPlan.Result.Ok).plan
        assertEquals(8, plan.screens.size)
        assertTrue("the plan must use the adaptive scaffold", plan.adaptive)
        assertEquals("home", plan.screens[0].role)
        assertEquals("exercise", plan.screens[1].filter)
        assertEquals("edit", plan.screens[6].role)
        assertEquals(9, plan.files.size)
        val again = AppPlan.parse(plan.json(), requireRoles = true)
        assertTrue("the saved plan must parse back with its roles: $again", again is AppPlan.Result.Ok)
    }

    @Test
    fun `an older plan without roles still parses when roles are not required`() {
        val result = AppPlan.parse(fiveScreenJson())
        assertTrue("expected Ok, got $result", result is AppPlan.Result.Ok)
        val plan = (result as AppPlan.Result.Ok).plan
        assertFalse("an old plan must stay on the old scaffold", plan.adaptive)
    }

    @Test
    fun `a production plan with a screen missing its role is refused`() {
        val missing = workoutJson().replace("\"role\":\"home\"", "\"role\":\"\"")
        val result = AppPlan.parse(missing, requireRoles = true)
        assertTrue("expected Bad, got $result", result is AppPlan.Result.Bad)
        assertTrue((result as AppPlan.Result.Bad).reason.contains("role"))
    }

    @Test
    fun `a filter on a non-list screen is refused`() {
        val bad = workoutJson().replace("\"role\":\"home\"", "\"role\":\"home\",\"filter\":\"exercise\"")
        val result = AppPlan.parse(bad)
        assertTrue("expected Bad, got $result", result is AppPlan.Result.Bad)
        assertTrue((result as AppPlan.Result.Bad).reason.contains("filter"))
    }

    @Test
    fun `an unknown screen key is still refused`() {
        val bad = workoutJson().replace("\"role\":\"home\"", "\"role\":\"home\",\"extra\":1")
        val result = AppPlan.parse(bad)
        assertTrue("expected Bad, got $result", result is AppPlan.Result.Bad)
    }
}
