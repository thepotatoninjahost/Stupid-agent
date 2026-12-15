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
 * A model layout that is well-formed but binds no list would compile and then
 * crash when the screen opens.
 *
 * The job names the missing id, asks once more, and when the model still gets
 * it wrong it parks the step as not done and stops. App code never writes the
 * layout in the model's place, and nothing is built or tested.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LayoutBindingTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()

    private val plan = AppPlan(
        name = "Notes",
        slug = "binding_notes",
        screens = listOf(
            AppScreen("home", "My notes"),
            AppScreen("add", "New note"),
            AppScreen("detail", "One note"),
            AppScreen("extra_1", "About"),
        ),
        dataFields = listOf("title", "body"),
        files = listOf("Screens.kt", "res/layout/activity_home.xml"),
    )

    private val planJson = """
        {"name":"Notes","slug":"binding_notes","screens":[
          {"id":"home","title":"My notes"},
          {"id":"add","title":"New note"},
          {"id":"detail","title":"One note"},
          {"id":"extra_1","title":"About"}],
         "data_fields":["title","body"],
         "files":["Screens.kt","res/layout/activity_home.xml"]}
    """.trimIndent()

    @Test
    fun `a layout with a renamed list id is retried, then the job stops unfinished`() = runBlocking {
        val projects = Files.createTempDirectory("layout-binding").toFile()
        val project = File(projects, plan.slug)
        val prompts = mutableListOf<String>()
        var built = false
        val reply = """
            === FILE: res/layout/activity_home.xml ===
            <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
                android:orientation="vertical"
                android:layout_width="match_parent"
                android:layout_height="match_parent">
                <TextView android:id="@+id/title" android:layout_width="wrap_content" android:layout_height="wrap_content"/>
                <LinearLayout android:id="@+id/itemList" android:layout_width="match_parent" android:layout_height="wrap_content"/>
                <LinearLayout android:id="@+id/nav" android:layout_width="match_parent" android:layout_height="wrap_content"/>
                <Button android:id="@+id/add" android:layout_width="wrap_content" android:layout_height="wrap_content"/>
            </LinearLayout>
        """.trimIndent()

        val job = AppJob(
            context = context,
            projectsRoot = projects,
            sentence = "make me a notes app",
            keyFor = { "" },
            ctx = ToolContext(taskId = "binding", iteration = 0, workspaceUri = null) { ConsentDecision.ALLOWED },
            onCard = { },
            model = { prompt ->
                prompts += prompt
                when {
                    prompt.contains("Return ONLY this JSON shape") -> planJson
                    prompt.contains("Step: screen:home") -> reply
                    else -> StepModel.reply(prompt, plan)
                }
            },
            builder = { folder, id ->
                built = true
                PhoneBuilder.Build(true, File(folder, "app.apk"), listOf("build: stub"), null, id.packageName, id.label)
            },
            tester = { _, _ -> AppJob.Tested(false, "not run on a phone by this test") },
        )

        val card = job.run()

        val homePrompts = prompts.filter { it.contains("Step: screen:home") }
        assertEquals("the screen must be asked again once", 2, homePrompts.size)
        assertTrue("the retry must name the missing id: ${homePrompts[1].take(400)}", homePrompts[1].contains("list"))

        val home = requireNotNull(card.steps.firstOrNull { it.id == "screen:home" })
        assertEquals(StepStatus.WAITING, home.status)
        assertFalse("a step the model could not do must not be complete", home.complete)
        assertTrue("the step must name the id: '${home.note}'", home.note.contains("list"))
        assertTrue("the step must name the file: '${home.note}'", home.note.contains("res/layout/activity_home.xml"))
        assertTrue("the card must say what failed: '${card.note}'", card.note.contains("The model could not write res/layout/activity_home.xml"))
        assertTrue("the card must say the app is not finished: '${card.note}'", card.note.contains("not finished"))
        assertFalse("the job must not build after a failed screen", built)
        assertEquals("the build line must stay empty", "", card.built)
        assertEquals("the tested line must stay empty", "", card.tested)
        val saved = requireNotNull(JobStore.load(project))
        assertFalse("the job must not be marked finished", saved.finished)
        assertTrue(
            "the shell layout on disk must still bind the list",
            File(project, "res/layout/activity_home.xml").readText().contains("@+id/list"),
        )
    }
}
