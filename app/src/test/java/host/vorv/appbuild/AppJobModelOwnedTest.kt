package host.vorv.appbuild

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import host.vorv.agent.ConsentDecision
import host.vorv.forge.PhoneBuilder
import host.vorv.tools.ToolContext
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

/**
 * Order 11: one full model-owned job with a stand-in model (tests only).
 *
 * Proves the route: the model's plan names every file, every class and every
 * layout comes from the model's own reply (no canned width, no canned code),
 * a recalled lesson from an earlier job is put in front of the model, and the
 * card is filled only from the real test result.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AppJobModelOwnedTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()

    private val planJson = """
        {"name":"Habit Tracker","slug":"habit_model","screens":[
          {"id":"home","title":"Today","role":"home"},
          {"id":"habits","title":"Habits","role":"list"}],
         "data_fields":["name","count"],
         "files":["Main.kt","HabitsActivity.kt","res/layout/activity_home.xml","res/layout/activity_habits.xml"]}
    """.trimIndent()

    private fun layout(tag: String): String = """
        <?xml version="1.0" encoding="utf-8"?>
        <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
            android:orientation="vertical"
            android:layout_width="match_parent"
            android:layout_height="match_parent">
            <TextView android:id="@+id/title"
                android:layout_width="wrap_content"
                android:layout_height="wrap_content"
                android:text="$tag"/>
        </LinearLayout>
    """.trimIndent()

    @Test
    fun `a model-owned job writes only the model's classes and layouts and uses a recalled lesson`() = runBlocking {
        val projects = Files.createTempDirectory("model-owned-job").toFile()
        val prompts = mutableListOf<String>()
        val lesson = "App job for \"build a tracker\": planned Tracker. Outcome: passed the phone test."
        var testRan = false

        val job = AppJob(
            context = context,
            projectsRoot = projects,
            sentence = "build me a habit tracker",
            keyFor = { "" },
            ctx = ToolContext(taskId = "own", iteration = 0, workspaceUri = null) { ConsentDecision.ALLOWED },
            onCard = { },
            model = { prompt ->
                prompts += prompt
                when {
                    prompt.contains("Return ONLY this JSON shape") -> planJson
                    prompt.contains("Step: file:Main.kt") ->
                        "=== FILE: Main.kt ===\npackage host.vorv.app\n// MODEL_MAIN_MARKER from the model\n" +
                            "class Main : android.app.Activity()\n"
                    prompt.contains("Step: file:HabitsActivity.kt") ->
                        "=== FILE: HabitsActivity.kt ===\npackage host.vorv.app\n// MODEL_HABITS_MARKER\n" +
                            "class HabitsActivity : android.app.Activity()\n"
                    prompt.contains("Step: file:res/layout/activity_home.xml") ->
                        "=== FILE: res/layout/activity_home.xml ===\n" + layout("Today")
                    prompt.contains("Step: file:res/layout/activity_habits.xml") ->
                        "=== FILE: res/layout/activity_habits.xml ===\n" + layout("Habits")
                    else -> null
                }
            },
            builder = { folder, id ->
                PhoneBuilder.Build(true, File(folder, "app.apk"), listOf("build: stub"), null, id.packageName, id.label)
            },
            tester = { _, _ ->
                testRan = true
                AppJob.Tested(true, "5 of 5 steps passed on host.vorv.app.habit_model")
            },
            recallLessons = { sentence -> assertTrue(sentence.contains("habit tracker")); listOf(lesson) },
        )

        val card = job.run()
        val project = File(projects, "habit_model")

        assertTrue("the phone test must run", testRan)
        assertTrue("the card must carry the passed test: '${card.tested}'", card.tested.contains("5 of 5 steps passed"))
        assertTrue("the recalled lesson must be noted: '${card.note}'", card.note.contains("recalled 1 lesson(s)"))
        assertTrue(
            "the model must see the earlier lesson in its file prompts",
            prompts.filter { it.contains("Step: file:") }.all { it.contains(lesson) },
        )
        assertTrue("the plan prompt must forbid money apps", prompts.first { it.contains("Step: plan") }.contains("forbids money-management"))
        assertFalse("the plan prompt must not push a ledger", prompts.first { it.contains("Step: plan") }.contains("Income total"))

        assertEquals(
            "Main.kt must be the model's own file, not app code",
            "package host.vorv.app\n// MODEL_MAIN_MARKER from the model\nclass Main : android.app.Activity()",
            File(project, "Main.kt").readText().trim(),
        )
        assertEquals(
            "the second screen class must be the model's own file",
            "package host.vorv.app\n// MODEL_HABITS_MARKER\nclass HabitsActivity : android.app.Activity()",
            File(project, "HabitsActivity.kt").readText().trim(),
        )
        assertFalse("app code must not write Store.kt", File(project, "Store.kt").exists())
        assertFalse("app code must not write Screens.kt", File(project, "Screens.kt").exists())
        assertFalse("app code must not write LogActivity.kt", File(project, "LogActivity.kt").exists())
        assertTrue("the model layout must be on disk", File(project, "res/layout/activity_home.xml").readText().contains("Today"))
        assertTrue("the build plumbing manifest exists", File(project, "AndroidManifest.xml").isFile)

        val state = JobStore.load(project)
        assertTrue("the job must be saved finished", state != null && state.finished)
        assertTrue("every step is complete", state!!.steps.all { it.complete })
        assertEquals(
            "the shell step says only build files came from app code",
            true,
            state.step("shell")?.note?.contains("build files written by app code") == true,
        )
    }
}
