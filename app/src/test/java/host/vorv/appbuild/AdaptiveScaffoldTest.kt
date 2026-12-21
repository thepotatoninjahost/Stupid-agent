package host.vorv.appbuild

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Order 9: the adaptive scaffold is a general list/add/edit/report builder.
 * These checks name the exact generated pieces that make an edit form, a
 * filtered list and a saved update possible. Nothing here is about one app.
 */
class AdaptiveScaffoldTest {

    private val plan: AppPlan = (AppPlan.parse(
        """
        {"name":"Workout Tracker","slug":"workout_tracker","screens":[
          {"id":"home","title":"Workouts","role":"home"},
          {"id":"exercise","title":"Exercises","role":"list","filter":"exercise"},
          {"id":"add","title":"Log Session","role":"add"},
          {"id":"edit","title":"Edit Exercise","role":"edit"},
          {"id":"report","title":"Progress","role":"report"}],
         "data_fields":["kind","name","sets","reps"],
         "files":["Screens.kt","res/layout/activity_home.xml"]}
        """.trimIndent(),
        requireRoles = true,
    ) as AppPlan.Result.Ok).plan

    private val files: Map<String, String> =
        AppScaffold.files(plan, AppIdentity.Identity("host.vorv.app.workout_tracker", "Workout Tracker"))
            .associate { it.name to it.text }

    @Test
    fun `add and edit screens bind forms and the edit screen updates the chosen record`() {
        val add = files.getValue("AddActivity.kt")
        assertTrue(add.contains("store.add(field0.text.toString(), field1.text.toString(), field2.text.toString(), field3.text.toString())"))
        val edit = files.getValue("EditActivity.kt")
        assertTrue("the edit form must prefill the chosen entry", edit.contains("intent.getStringExtra(\"entry_id\")"))
        assertTrue(edit.contains("field2.setText(existing.sets)"))
        assertTrue(edit.contains("store.update(id, field0.text.toString()"))
        assertTrue("save must be wired by app code", edit.contains("findViewById<Button>(R.id.save).setOnClickListener"))
        val store = files.getValue("Store.kt")
        assertTrue("the store must update by id", store.contains("fun update(id: String, kind: String, name: String, sets: String, reps: String): Boolean"))
    }

    @Test
    fun `a list screen passes only its own kind and a row opens the edit screen`() {
        val exercise = files.getValue("ExerciseActivity.kt")
        assertTrue(exercise.contains("store.all().filter { it.kind == \"exercise\" }"))
        assertTrue(exercise.contains("Screens.show(this, \"exercise\", list,"))
        assertTrue("tapping a row must open Edit with its id", exercise.contains("intent.putExtra(\"entry_id\", id)"))
        assertTrue(exercise.contains("EditActivity::class.java"))
        assertTrue("every non-launcher screen has a working Back", exercise.contains("R.id.back).setOnClickListener { finish() }"))
        val report = files.getValue("ReportActivity.kt")
        assertFalse("a report screen must not bind form inputs", report.contains("R.id.input_"))
    }

    @Test
    fun `the launcher opens every screen and the layout ids match the role`() {
        val main = files.getValue("Main.kt")
        for (activity in listOf("ExerciseActivity", "AddActivity", "EditActivity", "ReportActivity")) {
            assertTrue("Main must open $activity", main.contains("$activity::class.java"))
        }
        assertTrue(main.contains("Screens.show(this, \"home\", list, store.all())"))
        assertTrue(
            "the launcher nav must stack every screen so eight screens are all reachable",
            main.contains("nav.orientation = LinearLayout.VERTICAL"),
        )
        for (screen in plan.screens) {
            val layout = files.getValue(plan.layoutFor(screen))
            val ids = AppScaffold.requiredIds(plan, screen)
            assertEquals("${screen.id} layout ids", emptyList<String>(), LayoutCheck.missing(layout, ids))
            assertTrue(
                "${screen.id} layout types",
                LayoutCheck.wrongTypes(layout, plan, screen).isEmpty(),
            )
        }
        val layoutMap = files.getValue("res/layout/activity_exercise.xml")
        assertFalse("a list screen layout has no input box", layoutMap.contains("@+id/input_"))
        assertTrue(layoutMap.contains("@+id/back"))
    }

    @Test
    fun `the model contract names the exact screen id passed to show`() {
        val spec = AppScaffold.spec(plan)
        assertTrue(
            "the model must know that show() receives ids, not titles",
            spec.contains("The `screen` argument is always the screen id, not the title"),
        )
        for (screen in plan.screens) {
            assertTrue(
                "the contract must name the id ${screen.id} and its title ${screen.title}",
                spec.contains("\"${screen.id}\" = title \"${screen.title}\""),
            )
            assertTrue(
                "the role line must use the id ${screen.id}",
                spec.contains("id \"${screen.id}\" (${screen.title})"),
            )
        }
        assertFalse("a title-only role line must be gone", spec.contains("list = \"Exercises\""))
    }

    @Test
    fun `the model contract asks for a real summary and list buttons`() {
        val spec = AppScaffold.spec(plan)
        assertTrue(spec.contains("Total entries: "))
        assertTrue(spec.contains("2 saved entries must show exactly: Total entries: 2."))
        assertTrue(spec.contains("onOpen(entry.id)"))
        assertTrue(spec.contains("Entry(id: String, kind: String, name: String, sets: String, reps: String)"))
        assertTrue(spec.contains("Do not replace Save or Back"))
        assertFalse("the old money wording must be gone", spec.contains("Income total"))
    }
}
