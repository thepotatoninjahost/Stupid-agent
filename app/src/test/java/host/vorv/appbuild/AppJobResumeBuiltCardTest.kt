package host.vorv.appbuild

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import host.vorv.agent.ConsentDecision
import host.vorv.forge.PhoneBuilder
import host.vorv.tools.ToolContext
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

/**
 * Order 8: resuming a job whose build already finished must reuse the APK on
 * disk and show its real bytes and sha256 on the card. Without that the card
 * says "Built: not yet" and the finished app is saved as a failed task.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AppJobResumeBuiltCardTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()

    @Test
    fun `resuming after a finished build reports the saved APK and finishes`() = runBlocking {
        val projects = Files.createTempDirectory("resume-built").toFile()
        val sentence = "make me a notes app"
        val planJson = """
            {"name":"Notes","slug":"resume_built","screens":[{"id":"home","title":"Home"}],
             "data_fields":["title"],"files":["Screens.kt"]}
        """.trimIndent()
        val plan = (AppPlan.parse(planJson) as AppPlan.Result.Ok).plan
        val project = File(projects, plan.slug).apply { mkdirs() }
        val apk = File(project, "app.apk")
        val bytes = "APK-TEST-BYTES-1234567890".toByteArray()
        apk.writeBytes(bytes)
        val steps = JobSteps.forPlan(plan).map { step ->
            when (step.id) {
                "test" -> step
                "build" -> step.copy(
                    status = StepStatus.DONE,
                    attempts = 1,
                    note = "built in 1 build(s); host.vorv.app.resume_built",
                )
                else -> step.copy(status = StepStatus.DONE, attempts = 1, note = "already done")
            }
        }
        val saved = JobState(
            sentence = sentence,
            planJson = plan.json(),
            steps = steps,
            consentGiven = true,
        )
        assertTrue(JobStore.save(project, saved))

        val cards = mutableListOf<AppBuildCard>()
        val job = AppJob(
            context = context,
            projectsRoot = projects,
            sentence = sentence,
            keyFor = { "" },
            ctx = ToolContext(taskId = "resume-built", iteration = 0, workspaceUri = null) { ConsentDecision.ALLOWED },
            onCard = { cards += it },
            model = { error("a resumed job with a finished build must not call the model") },
            builder = { _, _ -> error("a resumed job with a finished build must not build again") },
            tester = { _, built ->
                assertTrue("the saved APK must be carried into the phone test", built.ok && built.apk != null)
                AppJob.Tested(true, "1 of 1 steps passed on host.vorv.app.resume_built")
            },
        )

        val card = job.run()

        assertTrue(
            "the resumed card must report the APK: '${card.built}'",
            card.built.startsWith("app.apk, ${bytes.size} bytes, sha256 "),
        )
        assertTrue("the test step must be complete", card.steps.first { it.id == "test" }.complete)
        val after = requireNotNull(JobStore.load(project))
        assertTrue("the job must be finished", after.finished)
    }
}
