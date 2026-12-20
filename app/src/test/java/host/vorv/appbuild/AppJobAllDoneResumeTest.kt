package host.vorv.appbuild

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import host.vorv.agent.ConsentDecision
import host.vorv.forge.sha256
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
 * Order 9: a job saved with every step DONE but FINISHED=0 (the process died
 * between the last step and the finish write) must report the saved result and
 * finish, without proving a model or building again. Before this it stayed
 * unfinished forever and could never report its APK.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AppJobAllDoneResumeTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()

    @Test
    fun `a saved job with every step done finishes and reports the saved APK`() = runBlocking {
        val projects = Files.createTempDirectory("all-done-resume").toFile()
        val sentence = "build me a real app"
        val planJson = """
            {"name":"Notes","slug":"all_done","screens":[{"id":"home","title":"Home","role":"home"}],
             "data_fields":["title"],"files":["Screens.kt"]}
        """.trimIndent()
        val plan = (AppPlan.parse(planJson, requireRoles = true) as AppPlan.Result.Ok).plan
        val project = File(projects, plan.slug).apply { mkdirs() }
        val apk = File(project, "app.apk")
        apk.writeBytes("APK-ALL-DONE-BYTES-0123456789".toByteArray())
        val steps = JobSteps.forPlan(plan).map { step ->
            when (step.id) {
                "build" -> step.copy(status = StepStatus.DONE, attempts = 1, note = "built in 1 build(s); host.vorv.app.all_done")
                "test" -> step.copy(status = StepStatus.DONE, attempts = 1, note = "1 of 1 steps passed on host.vorv.app.all_done · checked in one run")
                else -> step.copy(status = StepStatus.DONE, attempts = 1, note = "already done")
            }
        }
        val saved = JobState(
            sentence = sentence,
            planJson = plan.json(),
            steps = steps,
            madeFiles = plan.files.toSet(),
            modelFiles = plan.files.toSet(),
            consentGiven = true,
            finished = false,
        )
        assertTrue(JobStore.save(project, saved))

        val job = AppJob(
            context = context,
            projectsRoot = projects,
            sentence = sentence,
            keyFor = { "" },
            ctx = ToolContext(taskId = "all-done", iteration = 0, workspaceUri = null) { ConsentDecision.ALLOWED },
            onCard = { },
            builder = { _, _ -> error("an all-done resumed job must not build again") },
            tester = { _, _ -> error("an all-done resumed job must not test again") },
        )

        val card = job.run()

        assertTrue(
            "the card must show the saved APK bytes and hash: '${card.built}'",
            card.built.startsWith("app.apk, ${apk.length()} bytes, sha256 "),
        )
        assertTrue("the saved sha must be reported", card.built.contains(sha256(apk).take(16)))
        assertEquals("1 of 1 steps passed on host.vorv.app.all_done · checked in one run", card.tested)
        val after = requireNotNull(JobStore.load(project))
        assertTrue("the saved job must now be finished", after.finished)
        assertEquals("", after.question)
    }
}
