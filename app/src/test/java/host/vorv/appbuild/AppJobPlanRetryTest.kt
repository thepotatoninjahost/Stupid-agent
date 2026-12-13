package host.vorv.appbuild

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import host.vorv.agent.ConsentDecision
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
 * A writer that never returns a usable plan must cost exactly one retry, and
 * then one question to the owner — never a loop. No tools, no network.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AppJobPlanRetryTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()

    @Test
    fun `bad json gets exactly one retry and then one question`() = runBlocking {
        val projects = Files.createTempDirectory("appjob-retry").toFile()
        var planCalls = 0
        val cards = mutableListOf<AppBuildCard>()

        val job = AppJob(
            context = context,
            projectsRoot = projects,
            sentence = "make me a notes app",
            keyFor = { "" },
            ctx = ToolContext(taskId = "retry", iteration = 0, workspaceUri = null) { ConsentDecision.ALLOWED },
            onCard = { cards += it },
            model = {
                planCalls++
                "I am afraid I cannot produce JSON."
            },
            builder = { _, _ -> error("a refused plan must not reach the builder") },
            tester = { _, _ -> error("a refused plan must not reach the phone test") },
        )

        val card = job.run()

        assertEquals("the plan must be asked exactly twice: once and one retry", 2, planCalls)
        assertTrue(
            "the job must ask the owner one question, not loop: '${card.note}'",
            card.note.contains("I asked twice and could not get a usable plan") &&
                card.note.contains("Tell me the app name"),
        )
        assertEquals("nothing may be built", "", card.built)
        assertEquals("nothing may be written", "", card.wrote)
        assertTrue(
            "a refused plan must not create a project folder",
            (projects.listFiles() ?: emptyArray()).isEmpty(),
        )
        assertTrue("the card must have five lines", card.lines().size == 5)
    }
}
