package host.vorv.appbuild

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Order 10: a non-ledger adaptive plan must not be forced through money fields
 * or money totals. A workout tracker has its own fields and a real summary
 * that the generated Screens.kt can compile against.
 */
class AdaptiveScaffoldNonLedgerTest {

    private val plan: AppPlan = (AppPlan.parse(
        """
        {"name":"Workout Tracker","slug":"workout_tracker","screens":[
          {"id":"workouts","title":"Workouts","role":"home"},
          {"id":"exercises","title":"Exercises","role":"list"},
          {"id":"log_session","title":"Log Session","role":"add"},
          {"id":"history","title":"History","role":"list"},
          {"id":"progress","title":"Progress","role":"report"},
          {"id":"goals","title":"Goals","role":"list"},
          {"id":"add_exercise","title":"Add Exercise","role":"add"},
          {"id":"edit_exercise","title":"Edit Exercise","role":"edit"}],
         "data_fields":["kind","name","sets","reps","weight","date"],
         "files":["Screens.kt","res/layout/activity_workouts.xml","res/layout/activity_exercises.xml",
                  "res/layout/activity_log_session.xml","res/layout/activity_history.xml",
                  "res/layout/activity_progress.xml","res/layout/activity_goals.xml",
                  "res/layout/activity_add_exercise.xml","res/layout/activity_edit_exercise.xml"]}
        """.trimIndent(),
        requireRoles = true,
    ) as AppPlan.Result.Ok).plan

    @Test
    fun `a non-ledger contract never demands missing money fields`() {
        val spec = AdaptiveScaffold.spec(plan)
        assertFalse("must not reference a missing amount field", spec.contains("entry.amount"))
        assertFalse("must not reference money amount", spec.contains("amountOf"))
        assertFalse("must not reference money formatting", spec.contains("money("))
        assertFalse("must not demand Income total", spec.contains("Income total"))
        assertFalse("must not demand Bills total", spec.contains("Bills total"))
        assertTrue("must name the real summary", spec.contains("Total entries: "))
        assertTrue("must list the real fields", spec.contains("entry.kind") && spec.contains("entry.weight"))
        assertTrue("must list every entry button", spec.contains("onOpen(entry.id)"))
        assertTrue("must tell the model only real fields exist", spec.contains("Never reference any other field"))
    }

    @Test
    fun `the generated shell works for eight non-ledger screens`() {
        val files = AppScaffold.files(plan, AppIdentity.Identity("host.vorv.app.workout_tracker", "Workout Tracker"))
            .associate { it.name to it.text }
        assertTrue(files.getValue("Main.kt").contains("LogSessionActivity::class.java"))
        assertTrue(files.getValue("Main.kt").contains("EditExerciseActivity::class.java"))
        val edit = files.getValue("EditExerciseActivity.kt")
        assertTrue(edit.contains("store.update(id, field0.text.toString()"))
        assertTrue(edit.contains("field2.setText(existing.sets)"))
    }
}
