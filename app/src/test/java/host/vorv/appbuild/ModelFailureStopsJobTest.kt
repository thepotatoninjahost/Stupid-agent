package host.vorv.appbuild

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import host.vorv.agent.ConsentDecision
import host.vorv.forge.PhoneBuilder
import host.vorv.tools.ToolContext
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

/**
 * A model error must stop the job and say plainly what failed.
 *
 * Before this, AppJob.ask() caught every exception and returned null; after two
 * failed tries app code wrote the file, marked the step TAKEN, and JobState
 * counted TAKEN as complete. A dead model call therefore still produced a
 * "finished" app. None of that may happen now.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ModelFailureStopsJobTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()

    private val planJson = """
        {"name":"Notes","slug":"fail_notes","screens":[
          {"id":"home","title":"My notes"},
          {"id":"add","title":"New note"},
          {"id":"detail","title":"One note"},
          {"id":"extra_1","title":"About"}],
         "data_fields":["title","body"],"files":["Screens.kt"]}
    """.trimIndent()

    private val screensReply = """
        === FILE: Screens.kt ===
        package host.vorv.app

        object Screens {
            fun show() = Unit
        }
    """.trimIndent()

    @Test
    fun `a model exception stops the job with its reason and nothing is marked done`() = runBlocking {
        val projects = Files.createTempDirectory("model-failure").toFile()
        val prompts = mutableListOf<String>()
        var built = false
        var tested = false

        val job = AppJob(
            context = context,
            projectsRoot = projects,
            sentence = "make me a notes app",
            keyFor = { "" },
            ctx = ToolContext(taskId = "fail", iteration = 0, workspaceUri = null) { ConsentDecision.ALLOWED },
            onCard = { },
            model = { prompt ->
                prompts += prompt
                when {
                    prompt.contains("Return ONLY this JSON shape") -> planJson
                    prompt.contains("Step: screen:home") -> throw RuntimeException("network down on the model")
                    prompt.contains(AppJob.WRITE_MARKER) -> screensReply
                    else -> null
                }
            },
            builder = { folder, id ->
                built = true
                PhoneBuilder.Build(true, File(folder, "app.apk"), listOf("build: stub"), null, id.packageName, id.label)
            },
            tester = { _, _ ->
                tested = true
                AppJob.Tested(true, "1 of 1 steps passed on host.vorv.app.fail_notes")
            },
        )

        val card = job.run()

        assertTrue(
            "the failure reason must reach the owner: '${card.note}'",
            card.note.contains("network down on the model"),
        )
        assertTrue(
            "the failed step must be named: '${card.note}'",
            card.note.contains("activity_home.xml"),
        )
        assertTrue(
            "the card must say the app is not finished: '${card.note}'",
            card.note.contains("not finished"),
        )
        assertFalse("the build must not run after a model failure", built)
        assertFalse("the phone test must not run after a model failure", tested)
        assertEquals("the built line must stay empty", "", card.built)
        assertEquals("the tested line must stay empty", "", card.tested)
        assertFalse("the summary must not claim a passing phone test", card.summary().contains("steps passed"))

        val home = requireNotNull(card.steps.firstOrNull { it.id == "screen:home" }) { "no screen:home step: ${card.steps.map { it.id }}" }
        assertFalse("a step the model could not do must not be complete", home.complete)
        assertTrue(
            "the step must carry the failure reason: '${home.note}'",
            home.note.contains("network down on the model"),
        )
        assertEquals(StepStatus.WAITING, home.status)

        val saved = JobStore.load(File(projects, "fail_notes"))
        assertNotNull("the job state must be saved", saved)
        assertFalse("the job must not be marked finished", saved!!.finished)
        assertEquals(
            "the build step must still be waiting",
            StepStatus.WAITING,
            saved.step("build")?.status,
        )
        assertEquals("the plan step was done before the failure", StepStatus.DONE, saved.step("plan")?.status)
        val earlier = setOf("plan", "read", "shell")
        assertTrue(
            "every screen, file, build and test step must be unfinished",
            saved.steps.filter { it.id !in earlier }.none { it.complete },
        )
    }

    @Test
    fun `the content prompt asks for the marker line the parser requires`() = runBlocking {
        val projects = Files.createTempDirectory("content-prompt").toFile()
        val prompts = mutableListOf<String>()

        val job = AppJob(
            context = context,
            projectsRoot = projects,
            sentence = "make me a notes app",
            keyFor = { "" },
            ctx = ToolContext(taskId = "content-prompt", iteration = 0, workspaceUri = null) { ConsentDecision.ALLOWED },
            onCard = { },
            model = { prompt ->
                prompts += prompt
                when {
                    prompt.contains("Return ONLY this JSON shape") -> planJson
                    prompt.contains("Step: screen:") -> {
                        val path = Regex("=== FILE: (res/layout/activity_[a-z0-9_]+\\.xml) ===")
                            .find(prompt)!!.groupValues[1]
                        "=== FILE: $path ===\n" + layoutStub()
                    }
                    prompt.contains(AppJob.WRITE_MARKER) -> screensReply
                    else -> null
                }
            },
            builder = { folder, id ->
                PhoneBuilder.Build(true, File(folder, "app.apk"), listOf("build: stub"), null, id.packageName, id.label)
            },
            tester = { _, _ -> AppJob.Tested(true, "1 of 1 steps passed on host.vorv.app.fail_notes") },
        )
        job.run()

        val contentPrompt = prompts.firstOrNull { it.contains("Step: content:Screens.kt") }
            ?: error("the content step was never asked: ${prompts.map { it.take(40) }}")
        assertTrue(
            "the content prompt must name the exact marker line the parser needs: $contentPrompt",
            contentPrompt.contains("=== FILE: Screens.kt ==="),
        )
        assertFalse(
            "the content prompt must not tell the model to return bare content while the parser needs a marker",
            contentPrompt.contains("Return the file content only"),
        )
    }

    private fun layoutStub(): String {
        val fields = listOf("input_title", "input_body", "save", "back")
        val editable = fields.joinToString("\n") { id ->
            if (id.startsWith("input_")) {
                "<EditText android:id=\"@+id/$id\" android:layout_width=\"match_parent\" android:layout_height=\"wrap_content\"/>"
            } else {
                "<Button android:id=\"@+id/$id\" android:layout_width=\"wrap_content\" android:layout_height=\"wrap_content\"/>"
            }
        }
        return """
            <?xml version="1.0\" encoding=\"utf-8\"?>
            <LinearLayout xmlns:android=\"http://schemas.android.com/apk/res/android\"
                android:orientation=\"vertical\" android:layout_width=\"match_parent\" android:layout_height=\"match_parent\">
                <TextView android:id=\"@+id/title\" android:layout_width=\"wrap_content\" android:layout_height=\"wrap_content\"/>
                $editable
                <LinearLayout android:id=\"@+id/nav\" android:layout_width=\"match_parent\" android:layout_height=\"wrap_content\" android:orientation=\"vertical\"/>
                <LinearLayout android:id=\"@+id/list\" android:layout_width=\"match_parent\" android:layout_height=\"0dp\" android:layout_weight=\"1\" android:orientation=\"vertical\"/>
            </LinearLayout>
        """.trimIndent()
    }

    @Test
    fun `a step left TAKEN by an older job is not finished`() {
        val step = JobStep("screen:home", "its layout", StepStatus.TAKEN, 2, "app code wrote it")
        assertFalse("TAKEN never means the work is done", step.complete)
        val state = JobState(sentence = "make me an app", steps = listOf(step, JobStep("build", "build the APK")))
        assertEquals("the old taken step must be offered again", "screen:home", state.nextStep()?.id)
        assertFalse("a job with an unfinished step is not complete", state.allStepsComplete())
        assertNull("no step is complete yet", state.steps.firstOrNull { it.complete })
    }
}
