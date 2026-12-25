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
 * A layout the model wrote in its screen step fails the resource compile.
 *
 * The failure names `res/layout/activity_home.xml`, not its bare file name.
 * The repair step must keep that path, read the model's file from there, send
 * the resource error back to the model, and rebuild once with the fix.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AppJobLayoutRepairTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()

    private val planJson = """
        {"name":"Notes","slug":"layout_repair","screens":[
          {"id":"home","title":"My notes"}],
         "data_fields":["title","body"],"files":["Screens.kt"]}
    """.trimIndent()

    @Test
    fun `a resource error in a model layout is sent back with its full path and repaired`() = runBlocking {
        val projects = Files.createTempDirectory("layout-repair").toFile()
        val plan = (AppPlan.parse(planJson) as AppPlan.Result.Ok).plan
        val repairs = mutableListOf<String>()
        var builds = 0
        val cards = mutableListOf<AppBuildCard>()

        val job = AppJob(
            context = context,
            projectsRoot = projects,
            sentence = "make me a notes app",
            keyFor = { "" },
            ctx = ToolContext(taskId = "layout-repair", iteration = 0, workspaceUri = null) { ConsentDecision.ALLOWED },
            onCard = { cards += it },
            model = { prompt ->
                when {
                    prompt.contains("Return ONLY this JSON shape") -> planJson
                    prompt.contains("did not compile") -> {
                        repairs += prompt
                        StepModel.layout(plan, plan.screens.first())
                    }
                    prompt.contains("Step: screen:home") ->
                        // Well-formed for the layout check, but the builder below
                        // reports the resource compiler's rejection of this file.
                        StepModel.reply(prompt, plan)
                    else -> StepModel.reply(prompt, plan)
                }
            },
            builder = { folder, id ->
                builds++
                if (builds == 1) {
                    PhoneBuilder.Build(
                        ok = false,
                        apk = null,
                        steps = listOf("FAIL resources: not valid XML"),
                        error = "not valid XML",
                        failureFile = plan.layoutFor(plan.screens.first()),
                    )
                } else {
                    PhoneBuilder.Build(
                        ok = true,
                        apk = File(folder, "app.apk"),
                        steps = listOf("build: stub"),
                        error = null,
                        packageName = id.packageName,
                        label = id.label,
                    )
                }
            },
            tester = { _, _ -> AppJob.Tested(true, "1 of 1 step passed on host.vorv.app.layout_repair") },
        )

        val card = job.run()
        val layoutPath = plan.layoutFor(plan.screens.first())

        assertEquals("the repair must trigger exactly one rebuild", 2, builds)
        assertEquals("the model must get one repair request", 1, repairs.size)
        assertTrue(
            "the repair must name the full project path: ${repairs.single().take(120)}",
            repairs.single().contains("Your file $layoutPath did not compile."),
        )
        assertTrue(
            "the repair must carry the resource error",
            repairs.single().contains("not valid XML"),
        )
        val repaired = File(projects, "layout_repair/$layoutPath").readText()
        assertTrue("the repaired layout must be the model's fixed version", repaired.contains("@+id/list"))
        assertTrue("the card must report the APK: ${card.built}", card.built.isNotBlank())
    }
}
