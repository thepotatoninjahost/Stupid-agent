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
 * Order 8: a model layout whose id is on the wrong view type compiles but
 * crashes when the screen opens (a ScrollView named "list" cast to a
 * LinearLayout). The layout step must refuse it and name the expected type.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LayoutBindingTypesTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()

    private val plan = AppPlan(
        name = "Tracker",
        slug = "layout_types",
        screens = listOf(AppScreen("home", "Home")),
        dataFields = listOf("title"),
        files = listOf("Screens.kt", "res/layout/activity_home.xml"),
    )

    private val wrongHomeXml = """
        <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
            android:orientation="vertical"
            android:layout_width="match_parent"
            android:layout_height="match_parent">
            <TextView android:id="@+id/title" android:layout_width="wrap_content" android:layout_height="wrap_content"/>
            <ScrollView android:id="@+id/list" android:layout_width="match_parent" android:layout_height="0dp">
                <LinearLayout android:layout_width="match_parent" android:layout_height="wrap_content"/>
            </ScrollView>
            <LinearLayout android:id="@+id/nav" android:layout_width="match_parent" android:layout_height="wrap_content"/>
        </LinearLayout>
    """.trimIndent()

    private val wrongListType = "=== FILE: res/layout/activity_home.xml ===\n" + wrongHomeXml

    @Test
    fun `a ScrollView named list is refused and the expected type is named`() {
        val issues = LayoutCheck.wrongTypes(wrongHomeXml, plan, plan.screens.first())
        val text = issues.joinToString("\n")
        assertTrue("must name the list id: $text", text.contains("list"))
        assertTrue("must name the expected LinearLayout: $text", text.contains("LinearLayout"))
        assertTrue("must name the actual ScrollView: $text", text.contains("ScrollView"))
    }

    @Test
    fun `the scaffold-shaped layout has no wrong types`() {
        val good = StepModel.layout(plan, plan.screens.first())
        assertTrue("unexpected wrong types: ${LayoutCheck.wrongTypes(good, plan, plan.screens.first())}",
            LayoutCheck.wrongTypes(good, plan, plan.screens.first()).isEmpty())
    }

    @Test
    fun `the job retries a layout with the wrong list type and then builds`() = runBlocking {
        val projects = Files.createTempDirectory("layout-types").toFile()
        val prompts = mutableListOf<String>()
        var built = false
        val planJson = """
            {"name":"Tracker","slug":"layout_types","screens":[{"id":"home","title":"Home"}],
             "data_fields":["title"],"files":["Screens.kt","res/layout/activity_home.xml"]}
        """.trimIndent()
        val job = AppJob(
            context = context,
            projectsRoot = projects,
            sentence = "make me a tracker app",
            keyFor = { "" },
            ctx = ToolContext(taskId = "types", iteration = 0, workspaceUri = null) { ConsentDecision.ALLOWED },
            onCard = { },
            model = { prompt ->
                prompts += prompt
                when {
                    prompt.contains("Return ONLY this JSON shape") -> planJson
                    prompt.contains("Step: screen:home") ->
                        if (prompts.count { it.contains("Step: screen:home") } == 1) wrongListType
                        else StepModel.reply(prompt, plan)
                    else -> StepModel.reply(prompt, plan)
                }
            },
            builder = { folder, id ->
                built = true
                PhoneBuilder.Build(true, File(folder, "app.apk"), listOf("build: stub"), null, id.packageName, id.label)
            },
            tester = { _, _ -> AppJob.Tested(true, "phone test passed") },
        )

        val card = job.run()

        val homePrompts = prompts.filter { it.contains("Step: screen:home") }
        assertEquals("the layout must be asked again once", 2, homePrompts.size)
        assertTrue("the retry must name the expected type: ${homePrompts[1].take(600)}",
            homePrompts[1].contains("LinearLayout"))
        assertTrue("the retry must name the bad type: ${homePrompts[1].take(600)}",
            homePrompts[1].contains("ScrollView"))
        assertTrue("the job must build after the corrected layout: ${card.note}", built)
        assertEquals("2 of 2 files written", card.wrote)
        assertTrue("the job must finish its phone test: ${card.note}", card.tested.contains("passed"))
    }
}
