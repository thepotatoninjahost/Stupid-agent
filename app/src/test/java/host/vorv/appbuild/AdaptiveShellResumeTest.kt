package host.vorv.appbuild

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import host.vorv.agent.ConsentDecision
import host.vorv.tools.ToolContext
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

/**
 * Order 9: resuming the shell over an existing project must not stop on its
 * own launcher-icon bytes. Those PNGs exist on disk, are written by app code,
 * and are never in the model's text read statements. Before this fix the shell
 * refused with "I have not read res/mipmap-mdpi/ic_launcher.png", parked the
 * job, and asked the owner to read an icon.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AdaptiveShellResumeTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `shell resume over an existing project rewrites its own icon bytes without a text read`() = runBlocking {
        val root = Files.createTempDirectory("shell-resume").toFile()
        val planJson = """
            {"name":"Shell Resume","slug":"shell_resume","screens":[
              {"id":"home","title":"Home","role":"home"},
              {"id":"add","title":"Add Entry","role":"add"}],
             "data_fields":["kind","name","amount"],
             "files":["Screens.kt","res/layout/activity_home.xml","res/layout/activity_add.xml"]}
        """.trimIndent()
        val plan = (AppPlan.parse(planJson, requireRoles = true) as AppPlan.Result.Ok).plan
        val project = File(root, plan.slug).apply { mkdirs() }
        val identity = AppIdentity.Identity("host.vorv.app.shell_resume", "Shell Resume")
        // An earlier run wrote the shell, including the binary icons, and its
        // job state was replaced by a new request for the same app folder.
        for (file in AppScaffold.files(plan, identity)) {
            val target = File(project, file.name)
            target.parentFile?.mkdirs()
            if (file.bytes != null) target.writeBytes(file.bytes) else target.writeText(file.text)
        }
        // The old job also left its own plan record behind, which is not part
        // of the model's text read statements either.
        File(project, AppJob.PLAN_FILE).writeText("{\"name\":\"old\"}")
        val steps = JobSteps.forPlan(plan).map { step ->
            when (step.id) {
                "plan" -> step.copy(status = StepStatus.DONE, attempts = 1, note = "planned")
                "read" -> step.copy(status = StepStatus.DONE, attempts = 1, note = "read the old project")
                else -> step
            }
        }
        val state = JobState(
            sentence = "build the shell resume app",
            planJson = plan.json(),
            steps = steps,
            // The earlier read step stated every text file it could read; the
            // binary launcher PNGs have no text statement.
            statements = AppScaffold.files(plan, identity)
                .filter { it.bytes == null }
                .associate { it.name to "existing shell text file" },
            consentGiven = true,
        )
        assertTrue(JobStore.save(project, state))

        val job = AppJob(
            context = context,
            projectsRoot = root,
            sentence = state.sentence,
            keyFor = { "" },
            ctx = ToolContext(taskId = "shell-resume", iteration = 0, workspaceUri = null) { ConsentDecision.ALLOWED },
            onCard = { },
            model = { null },
        )
        job.run()

        val after = requireNotNull(JobStore.load(project))
        val shell = requireNotNull(after.step("shell"))
        assertTrue(
            "the shell must finish over its own PNG icons, but it says: ${shell.note}",
            shell.status == StepStatus.DONE,
        )
        assertFalse(shell.note.contains("I have not read"))
        assertTrue(
            "the icon PNGs must be recorded as made by this job",
            "res/mipmap-mdpi/ic_launcher.png" in after.madeFiles,
        )
        assertTrue(
            "the app-owned plan file must be rewritten for the current plan",
            File(project, AppJob.PLAN_FILE).readText().contains("Shell Resume"),
        )
    }
}
