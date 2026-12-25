package host.vorv.appbuild

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import host.vorv.agent.ConsentDecision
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
 * A model that never returns a usable plan gets exactly one retry, then the
 * job stops plainly. App code does not invent a plan in the model's place, and
 * nothing is written or built when there is no plan.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AppJobPlanRetryTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()

    @Test
    fun `bad json gets exactly one retry and then the job stops without building`() = runBlocking {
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
                throw AssertionError("the builder must not run without a plan")
            },
            tester = { _, _ -> throw AssertionError("the tester must not run without a plan") },
        )

        val card = job.run()

        assertEquals("the plan must be asked exactly twice: once and one retry", 2, planCalls)
        assertTrue(
            "the card must say the model did not give a valid plan: '${card.note}'",
            card.note.contains("did not give a valid plan"),
        )
        assertTrue(
            "the card must say the app is not finished: '${card.note}'",
            card.note.contains("not finished"),
        )
        assertTrue(
            "the card must carry the refusal reason: '${card.note}'",
            card.note.contains("no JSON"),
        )
        assertEquals("no app may be built without a plan", 0, buildCalls)
        assertFalse("no project folder may be made without a plan", File(projects, "notes").exists())
        assertEquals("no plan may be shown", "", card.plan)
        assertEquals("nothing may be written", "", card.wrote)
        assertEquals("nothing may be built", "", card.built)
        assertEquals("nothing may be tested", "", card.tested)
        assertTrue("no steps exist without a plan", card.steps.isEmpty())
        assertTrue("the tested line must stay 'not yet': ${card.summary()}", card.summary().contains("Tested: not yet"))
        assertEquals("the card must have five lines", 5, card.lines().size)
    }
}
