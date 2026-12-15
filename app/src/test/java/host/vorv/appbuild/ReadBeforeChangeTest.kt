package host.vorv.appbuild

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import host.vorv.agent.ConsentDecision
import host.vorv.forge.PhoneBuilder
import host.vorv.tools.ToolContext
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

/**
 * Read before change. A job that edits an app it already built must read the
 * files on disk and say what each one does before it writes anything. The
 * stub records the prompt order and reads the file at read time, so the test
 * proves the read came first — it does not trust the job's own summary.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ReadBeforeChangeTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()

    private val planJson = """
        {"name":"Rebuild Notes","slug":"rebuild_notes","screens":[
          {"id":"home","title":"My notes"},
          {"id":"add","title":"New note"},
          {"id":"detail","title":"One note"},
          {"id":"extra_1","title":"About"}],
         "data_fields":["title","body"],"files":["Screens.kt"]}
    """.trimIndent()

    private val oldMain = "package host.vorv.app\n\n// OLD MAIN MARKER\nclass Main\n"
    private val oldScreens = "package host.vorv.app\n\n// OLD SCREENS MARKER\nobject Screens\n"
    private val newScreens = "package host.vorv.app\n\nobject Screens {\n    fun show(activity: android.app.Activity, screen: String, list: android.widget.LinearLayout, entries: List<Entry>, onOpen: (String) -> Unit) = Unit\n}\n"

    @Test
    fun `the job reads the old files and states their job before it writes`() = runBlocking {
        val work = Files.createTempDirectory("read-first").toFile()
        val projects = File(work, "projects")
        val project = File(projects, "rebuild_notes").apply { mkdirs() }
        File(project, "Main.kt").writeText(oldMain)
        File(project, "Screens.kt").writeText(oldScreens)

        val prompts = mutableListOf<String>()
        var seenAtRead: String? = null
        var built = false
        val cards = mutableListOf<AppBuildCard>()
        val plan = (AppPlan.parse(planJson) as AppPlan.Result.Ok).plan

        val job = AppJob(
            context = context,
            projectsRoot = projects,
            sentence = "add a screen to my notes app",
            keyFor = { "" },
            ctx = ToolContext(taskId = "read-first", iteration = 0, workspaceUri = null) { ConsentDecision.ALLOWED },
            onCard = { cards += it },
            model = { prompt ->
                prompts += prompt
                when {
                    prompt.contains("Return ONLY this JSON shape") -> planJson
                    prompt.contains(AppJob.READ_MARKER) -> {
                        seenAtRead = File(project, "Screens.kt").readText()
                        "Main.kt: the launcher activity\nScreens.kt: the screen bodies"
                    }
                    prompt.contains("Step: screen:") -> StepModel.reply(prompt, plan)
                    prompt.contains("Step: content:") -> "=== FILE: Screens.kt ===\n$newScreens"
                    else -> null
                }
            },
            builder = { folder, id ->
                built = true
                PhoneBuilder.Build(true, File(folder, "app.apk"), listOf("build: stub"), null, id.packageName, id.label)
            },
            tester = { _, _ -> AppJob.Tested(false, "not run on a phone by this test") },
        )

        val card = job.run()

        val readIndex = prompts.indexOfFirst { it.contains(AppJob.READ_MARKER) }
        val writeIndex = prompts.indexOfFirst { it.contains(AppJob.WRITE_MARKER) }
        assertTrue("the read prompt was never asked: ${prompts.map { it.take(40) }}", readIndex >= 0)
        assertTrue("no write prompt was asked", writeIndex >= 0)
        assertTrue("the write came before the read (read=$readIndex, write=$writeIndex)", readIndex < writeIndex)

        assertTrue("the read prompt must carry the old file's text", prompts[readIndex].contains("OLD SCREENS MARKER"))
        assertEquals("the old file must still be on disk when the read happens", oldScreens, seenAtRead)
        assertTrue(
            "the write prompt must carry what the read said: ${prompts[writeIndex].take(400)}",
            prompts[writeIndex].contains("the screen bodies"),
        )
        assertTrue("the card must say the files were read: '${card.read}'", card.read.contains("Main.kt"))
        assertTrue("the card must state what each file does: '${card.read}'", card.read.contains("the launcher activity"))
        assertTrue(
            "the change must still happen",
            File(project, "Screens.kt").readText().contains("fun show(activity: android.app.Activity"),
        )
        assertTrue(built)
    }

    @Test
    fun `when the read cannot be stated the job stops and changes nothing`() = runBlocking {
        val work = Files.createTempDirectory("read-refused").toFile()
        val projects = File(work, "projects")
        val project = File(projects, "rebuild_notes").apply { mkdirs() }
        File(project, "Main.kt").writeText(oldMain)
        File(project, "Screens.kt").writeText(oldScreens)

        val prompts = mutableListOf<String>()
        var built = false

        val job = AppJob(
            context = context,
            projectsRoot = projects,
            sentence = "add a screen",
            keyFor = { "" },
            ctx = ToolContext(taskId = "read-refused", iteration = 0, workspaceUri = null) { ConsentDecision.ALLOWED },
            onCard = { },
            model = { prompt ->
                prompts += prompt
                when {
                    prompt.contains("Return ONLY this JSON shape") -> planJson
                    prompt.contains(AppJob.READ_MARKER) -> "I would rather not."
                    else -> null
                }
            },
            builder = { _, _ ->
                built = true
                PhoneBuilder.Build(true, null, listOf("build: must not run"), null)
            },
            tester = { _, _ -> AppJob.Tested(false, "must not run") },
        )

        val card = job.run()

        assertTrue("the job must stop with a question: '${card.note}'", card.note.contains("did not change"))
        assertTrue("it must ask him, not guess: '${card.note}'", card.note.contains("Shall I"))
        assertEquals("the old file must be untouched", oldScreens, File(project, "Screens.kt").readText())
        assertTrue("no write prompt may be asked", prompts.none { it.contains(AppJob.WRITE_MARKER) })
        assertTrue("nothing may be built", !built)
        assertEquals("nothing may be called written", "", card.wrote)
        assertNull("no built line", card.built.ifBlank { null })
    }
}
