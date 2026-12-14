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
 * A writer that never returns a usable plan must cost exactly one retry — and
 * then Vorv plans it himself instead of stopping with a refusal.
 *
 * Slice 2's answer was "tell me the app name and I will try again", which is a
 * refusal by another name. His rule for slice 3: it stops only for a decision
 * only he can make. A default name, four screens and one file is not his
 * decision to make, so the job continues and the card says who planned it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AppJobPlanRetryTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()

    @Test
    fun `bad json gets exactly one retry and then Vorv plans the app himself`() = runBlocking {
        val projects = Files.createTempDirectory("appjob-retry").toFile()
        var planCalls = 0
        var buildCalls = 0
        val cards = mutableListOf<AppBuildCard>()

        val job = AppJob(
            context = context,
            projectsRoot = projects,
            sentence = "make me a notes app",
            keyFor = { "" },
            ctx = ToolContext(taskId = "retry", iteration = 0, workspaceUri = null) { ConsentDecision.ALLOWED },
            onCard = { cards += it },
            model = { prompt ->
                if (prompt.contains("Return ONLY this JSON shape")) planCalls++
                "I am afraid I cannot produce JSON."
            },
            builder = { folder, id ->
                buildCalls++
                PhoneBuilder.Build(true, File(folder, "app.apk"), listOf("build: stub"), null, id.packageName, id.label)
            },
            tester = { _, _ -> AppJob.Tested(false, "not run on a phone by this test") },
        )

        val card = job.run()

        assertEquals("the plan must be asked exactly twice: once and one retry", 2, planCalls)
        assertTrue(
            "the card must say the model refused and Vorv planned it: '${card.note}'",
            card.note.contains("planned it myself"),
        )
        assertTrue("the card must carry the question-free plan line: '${card.plan}'", card.plan.contains("Notes"))
        assertEquals("the job must not stop before the build", 1, buildCalls)
        assertTrue("the project folder must exist", File(projects, "notes").isDirectory)
        assertTrue("the card must list the steps", card.steps.isNotEmpty())
        assertEquals("the card must have five lines", 5, card.lines().size)
    }
}
