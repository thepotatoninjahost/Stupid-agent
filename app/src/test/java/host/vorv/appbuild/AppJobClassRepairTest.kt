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
 * Order 11: a real live job showed the model can write Main.kt that references
 * an activity class the other model file never declared. The build then failed
 * with an unresolved reference and the repair loop could not fix it because it
 * only rewrote Main.kt.
 *
 * Fix at cause: before compiling, app code checks every class the manifest
 * declares against the model's own sources. A missing class is written by the
 * model (one short reply, appended to the model's own Kotlin file).
 *
 * Fails on the old code: missingActivityClasses did not exist and the build ran
 * with the class still absent.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AppJobClassRepairTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()

    private val planJson = """
        {"name":"Habit Tracker","slug":"habit_repair","screens":[
          {"id":"home","title":"Today","role":"home"},
          {"id":"habits","title":"Habits","role":"list"}],
         "data_fields":["name","count"],
         "files":["Main.kt","Screens.kt","res/layout/activity_home.xml","res/layout/activity_habits.xml"]}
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
    fun `a class left out by the model is requested from the model before build`() = runBlocking {
        val projects = Files.createTempDirectory("class-repair").toFile()
        var missingPromptSeen = false
        var classPresentAtBuild = false

        val job = AppJob(
            context = context,
            projectsRoot = projects,
            sentence = "build me a habit tracker",
            keyFor = { "" },
            ctx = ToolContext(taskId = "repair", iteration = 0, workspaceUri = null) { ConsentDecision.ALLOWED },
            onCard = { },
            model = { prompt ->
                when {
                    prompt.contains("Return ONLY this JSON shape") -> planJson
                    prompt.contains("missing the Kotlin classes") -> {
                        missingPromptSeen = true
                        "class HabitsActivity : android.app.Activity() { }"
                    }
                    prompt.contains("Step: file:Main.kt") ->
                        "=== FILE: Main.kt ===\npackage host.vorv.app\n" +
                            "class Main : android.app.Activity() {\n" +
                            "    val next = HabitsActivity::class.java\n}\n"
                    prompt.contains("Step: file:Screens.kt") ->
                        "=== FILE: Screens.kt ===\npackage host.vorv.app\n" +
                            "abstract class BaseScreen : android.app.Activity()\n"
                    prompt.contains("Step: file:res/layout/activity_home.xml") ->
                        "=== FILE: res/layout/activity_home.xml ===\n" + layout("Today")
                    prompt.contains("Step: file:res/layout/activity_habits.xml") ->
                        "=== FILE: res/layout/activity_habits.xml ===\n" + layout("Habits")
                    else -> null
                }
            },
            builder = { folder, id ->
                classPresentAtBuild = File(folder, "Screens.kt").readText().contains("class HabitsActivity")
                PhoneBuilder.Build(true, File(folder, "app.apk"), listOf("build: stub"), null, id.packageName, id.label)
            },
            tester = { _, _ ->
                AppJob.Tested(true, "3 of 3 steps passed on host.vorv.app.habit_repair")
            },
        )

        val card = job.run()
        val project = File(projects, "habit_repair")

        assertTrue("the model must be asked for the missing class", missingPromptSeen)
        assertTrue("the model's class must be on disk before the build", classPresentAtBuild)
        assertTrue("the model's file keeps its own content", File(project, "Screens.kt").readText().contains("abstract class BaseScreen"))
        assertTrue("the model's class is appended as written", File(project, "Screens.kt").readText().contains("class HabitsActivity : android.app.Activity()"))
        assertTrue("the phone test must run after the repair: '${card.tested}'", card.tested.contains("3 of 3 steps passed"))
        assertTrue("the build step names the repair: '${card.note}'", card.note.contains("model added the missing classes"))
    }

    @Test
    fun `a reply cut off mid-file is refused and the model is asked for the complete file`() = runBlocking {
        val projects = Files.createTempDirectory("cut-repair").toFile()
        var mainCalls = 0
        var completeAtBuild = false

        val job = AppJob(
            context = context,
            projectsRoot = projects,
            sentence = "build me a habit tracker",
            keyFor = { "" },
            ctx = ToolContext(taskId = "cut", iteration = 0, workspaceUri = null) { ConsentDecision.ALLOWED },
            onCard = { },
            model = { prompt ->
                when {
                    prompt.contains("Return ONLY this JSON shape") -> planJson
                    prompt.contains("Step: file:Main.kt") -> {
                        mainCalls++
                        if (mainCalls == 1) {
                            "=== FILE: Main.kt ===\npackage host.vorv.app\nclass Main : android.app.Activity() {\n" +
                                "    fun broken() {\n"
                        } else {
                            "=== FILE: Main.kt ===\npackage host.vorv.app\n// COMPLETE_MAIN\n" +
                                "class Main : android.app.Activity() {\n    val next = HabitsActivity::class.java\n}\n"
                        }
                    }
                    prompt.contains("Step: file:Screens.kt") ->
                        "=== FILE: Screens.kt ===\npackage host.vorv.app\n" +
                            "class HabitsActivity : android.app.Activity() {}\n"
                    prompt.contains("Step: file:res/layout/activity_home.xml") ->
                        "=== FILE: res/layout/activity_home.xml ===\n" + layout("Today")
                    prompt.contains("Step: file:res/layout/activity_habits.xml") ->
                        "=== FILE: res/layout/activity_habits.xml ===\n" + layout("Habits")
                    else -> null
                }
            },
            builder = { folder, id ->
                val main = File(folder, "Main.kt").readText()
                completeAtBuild = main.contains("COMPLETE_MAIN") && AppJob.incompleteReason("Main.kt", main) == null
                PhoneBuilder.Build(true, File(folder, "app.apk"), listOf("build: stub"), null, id.packageName, id.label)
            },
            tester = { _, _ -> AppJob.Tested(true, "3 of 3 steps passed on host.vorv.app.habit_repair") },
        )

        val card = job.run()
        assertEquals("the cut-off reply must be refused once", 2, mainCalls)
        assertTrue("the build must see the complete file the model rewrote", completeAtBuild)
        assertTrue("the phone test must run: '${card.tested}'", card.tested.contains("3 of 3 steps passed"))
        assertTrue("the card names the refused cut: '${card.note}'", card.note.contains("cut off"))
    }

    @Test
    fun `incompleteReason catches an open brace, an open parenthesis and a cut-off tag`() {
        assertEquals("it is missing 2 closing brace(s)", AppJob.incompleteReason("Main.kt", "class Main {\n fun a() {\n"))
        assertEquals("it is missing 1 closing brace(s)", AppJob.incompleteReason("Main.kt", "class Main {\n fun a() { }\n"))
        assertEquals("it is missing 1 closing parenthesis(es)", AppJob.incompleteReason("Main.kt", "class Main {\n fun a(\n}\n"))
        assertEquals("it stops in the middle of a tag", AppJob.incompleteReason("res/layout/a.xml", "<LinearLayout><TextView"))
        assertEquals(null, AppJob.incompleteReason("Main.kt", "package host.vorv.app\nclass Main { val s = \"}\"; // }\n fun a() { }\n}\n"))
        assertEquals(null, AppJob.incompleteReason("res/layout/a.xml", layout("Today")))
    }

    @Test
    fun `missingActivityClasses names only classes no Kotlin source declares`() {
        val dir = Files.createTempDirectory("missing-classes").toFile()
        File(dir, "Main.kt").writeText("package host.vorv.app\nclass Main : android.app.Activity()\n")
        File(dir, "Screens.kt").writeText("package host.vorv.app\nabstract class Base : android.app.Activity()\n")
        assertEquals(listOf("HabitsActivity"), AppJob.missingActivityClasses(dir, listOf("Main", "HabitsActivity")))
        assertTrue(AppJob.missingActivityClasses(dir, listOf("Main")).isEmpty())
        assertFalse(dir.walkTopDown().any { it.name == "HabitsActivity.kt" })
    }
}
