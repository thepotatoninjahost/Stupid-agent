package host.vorv.appbuild

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import host.vorv.agent.ConsentDecision
import host.vorv.forge.PhoneBuilder
import host.vorv.tools.ToolContext
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

/**
 * A job stopped to ask the owner a question and saved its plan. When the owner
 * sends the same sentence again, the job must resume from the saved plan and
 * steps instead of planning from scratch and overwriting the state file.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AppJobResumeAfterQuestionTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()

    private val sentence = "make me a notes app"

    private val planJson = """
        {"name":"Notes","slug":"resume_notes","screens":[
          {"id":"home","title":"My notes"}],
         "data_fields":["title","body"],"files":["Screens.kt"]}
    """.trimIndent()

    @Test
    fun `resending the same sentence resumes the saved plan after a question`() = runBlocking {
        val projects = Files.createTempDirectory("resume-question").toFile()
        val plan = (AppPlan.parse(planJson) as AppPlan.Result.Ok).plan
        val project = File(projects, plan.slug).apply { mkdirs() }
        val allDone = JobSteps.forPlan(plan).map { step ->
            if (step.id == "build" || step.id == "test") step
            else step.copy(status = StepStatus.DONE, attempts = 1, note = "already done")
        }
        val saved = JobState(
            sentence = sentence,
            planJson = plan.json(),
            steps = allDone,
            consentGiven = true,
            question = "The app was built but not proven on the phone. Shall I try again?",
        )
        assertTrue(JobStore.save(project, saved))

        val prompts = mutableListOf<String>()
        val cards = mutableListOf<AppBuildCard>()
        val job = AppJob(
            context = context,
            projectsRoot = projects,
            sentence = sentence,
            keyFor = { "" },
            ctx = ToolContext(taskId = "resume-q", iteration = 0, workspaceUri = null) { ConsentDecision.ALLOWED },
            onCard = { cards += it },
            model = { prompt ->
                prompts += prompt
                planJson
            },
            builder = { folder, id ->
                PhoneBuilder.Build(
                    ok = true,
                    apk = File(folder, "app.apk"),
                    steps = listOf("build: stub"),
                    error = null,
                    packageName = id.packageName,
                    label = id.label,
                )
            },
            tester = { _, _ -> AppJob.Tested(true, "1 of 1 steps passed on host.vorv.app.resume_notes") },
        )

        val card = job.run()

        assertEquals("a resumed job must not plan again: $prompts", 0, prompts.size)
        assertTrue("the card must say it resumed: '${card.note}'", card.note.contains("resuming resume_notes"))
        assertTrue("the card must report the APK: '${card.built}'", card.built.isNotBlank())
        val after = requireNotNull(JobStore.load(project))
        assertTrue("the job must finish from the saved plan", after.finished)
        assertEquals("the owner's resend answers the question", "", after.question)
        assertTrue("all original steps must remain", after.steps.any { it.id == "screen:home" })
    }
}
