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
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

/**
 * A job is a list of steps, and each step is its own model call.
 *
 * The stand-in model answers one step at a time ([StepModel]) and the builder
 * is a stub, so what is proved here is the loop, the order, the card and the
 * saved state — not a real compile and not a real model. The big app test does
 * the real compile.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AppJobMultiStepTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()

    private fun stubBuild(folder: File, id: AppIdentity.Identity) = PhoneBuilder.Build(
        true,
        File(folder, "app.apk"),
        listOf("build: stub"),
        null,
        id.packageName,
        id.label,
    )

    @Test
    fun `each screen and each file is its own model call and the card lists every step`() = runBlocking {
        val projects = Files.createTempDirectory("multi-step").toFile()
        val plan = fiveScreenPlan()
        val prompts = mutableListOf<String>()
        val cards = mutableListOf<AppBuildCard>()

        val job = AppJob(
            context = context,
            projectsRoot = projects,
            sentence = "make me a notes app with settings",
            keyFor = { "" },
            ctx = ToolContext(taskId = "multi", iteration = 0, workspaceUri = null) { ConsentDecision.ALLOWED },
            onCard = { cards += it },
            model = { prompt ->
                prompts += prompt
                if (prompt.contains("Return ONLY this JSON shape")) fiveScreenJson()
                else StepModel.reply(prompt, plan)
            },
            builder = { folder, id -> stubBuild(folder, id) },
            tester = { _, _ -> AppJob.Tested(true, "5 of 5 steps passed on host.vorv.app.notes · checked in one run") },
        )

        val card = job.run()

        // 1. the step list is on the card, in the order the job ran it.
        val ids = card.steps.map { it.id }
        assertEquals("plan", ids.first())
        assertTrue("no read step: $ids", "read" in ids)
        assertTrue("no shell step: $ids", "shell" in ids)
        for (screen in plan.screens) assertTrue("no step for screen ${screen.id}: $ids", "screen:${screen.id}" in ids)
        assertTrue("no content step: $ids", "content:${AppPlan.REQUIRED_FILE}" in ids)
        for (path in listOf("res/values/model.xml", "Manifest.extra.xml", "ExtraInfo.kt")) {
            assertTrue("no step for $path: $ids", "file:$path" in ids)
        }
        assertEquals("the phone test is last", "test", ids.last())
        assertEquals("14 steps for five screens and five files", 14, ids.size)
        assertTrue("every step must be finished: ${card.steps.map { it.line() }}", card.steps.all { it.complete })
        assertTrue("the card summary must show the steps: ${card.summary()}", card.summary().contains("[x] screen:home"))

        // 2. one file-writing call per step: five screens, one content file, three features.
        val writePrompts = prompts.filter { it.contains(AppJob.WRITE_MARKER) }
        assertEquals(
            "one model call per file step: " + writePrompts.map { StepModel.stepId(it) },
            9,
            writePrompts.size,
        )
        for (screen in plan.screens) {
            assertEquals(
                "screen ${screen.id} must get exactly one call",
                1,
                writePrompts.count { it.contains("Step: screen:${screen.id}") },
            )
        }
        assertEquals(
            "the content file must get its own call",
            1,
            writePrompts.count { it.contains("Step: content:${AppPlan.REQUIRED_FILE}") },
        )

        // 3. the job is on disk, finished, with the same steps.
        val state = requireNotNull(JobStore.load(File(projects, plan.slug))) { "the job state was not saved" }
        assertTrue("the job must be saved as finished", state.finished)
        assertEquals(ids, state.steps.map { it.id })
        assertEquals("the card must show real bytes", true, card.built.isNotBlank())
        assertEquals("5 of 5 files written", card.wrote)
    }

    @Test
    fun `a screen whose layout is refused twice stops the job as not done`() = runBlocking {
        val projects = Files.createTempDirectory("never-stall").toFile()
        val plan = fiveScreenPlan()
        val prompts = mutableListOf<String>()
        val cards = mutableListOf<AppBuildCard>()
        var built = false

        // Well-formed XML that binds no list: it would crash the screen.
        val badLayout = StepModel.file(
            "res/layout/activity_home.xml",
            """
                <?xml version="1.0" encoding="utf-8"?>
                <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
                    android:orientation="vertical"
                    android:layout_width="match_parent"
                    android:layout_height="match_parent">
                    <TextView android:id="@+id/title" android:layout_width="wrap_content" android:layout_height="wrap_content"/>
                    <LinearLayout android:id="@+id/itemList" android:layout_width="match_parent" android:layout_height="wrap_content"/>
                    <LinearLayout android:id="@+id/nav" android:layout_width="match_parent" android:layout_height="wrap_content"/>
                    <Button android:id="@+id/add" android:layout_width="wrap_content" android:layout_height="wrap_content"/>
                </LinearLayout>
            """.trimIndent(),
        )

        val job = AppJob(
            context = context,
            projectsRoot = projects,
            sentence = "make me a notes app with settings",
            keyFor = { "" },
            ctx = ToolContext(taskId = "never-stall", iteration = 0, workspaceUri = null) { ConsentDecision.ALLOWED },
            onCard = { cards += it },
            model = { prompt ->
                prompts += prompt
                when {
                    prompt.contains("Return ONLY this JSON shape") -> fiveScreenJson()
                    prompt.contains("Step: screen:home") -> badLayout
                    else -> StepModel.reply(prompt, plan)
                }
            },
            builder = { folder, id ->
                built = true
                stubBuild(folder, id)
            },
            tester = { _, _ -> AppJob.Tested(false, "not run on a phone by this test") },
        )

        val card = job.run()

        // 1. it read the error and tried the same screen a second time, saying what broke.
        val homePrompts = prompts.filter { it.contains("Step: screen:home") }
        assertEquals("the screen must be asked again once", 2, homePrompts.size)
        assertTrue("the second call must name the missing id: ${homePrompts[1].take(400)}", homePrompts[1].contains("list"))

        // 2. it stopped plainly: the failed step is not done, nothing was built.
        val home = requireNotNull(card.steps.firstOrNull { it.id == "screen:home" })
        assertEquals(StepStatus.WAITING, home.status)
        assertFalse("the step must not count as done", home.complete)
        assertTrue("the step must say what broke: '${home.note}'", home.note.contains("list"))
        assertTrue("the step must name its file: '${home.note}'", home.note.contains("res/layout/activity_home.xml"))
        assertTrue("the card must say the model failed: '${card.note}'", card.note.contains("could not write"))
        assertTrue("the card must say the app is not finished: '${card.note}'", card.note.contains("not finished"))
        assertFalse("the job must not build after a failed step", built)
        assertEquals("the build line must stay empty", "", card.built)
        assertEquals("the tested line must stay empty", "", card.tested)
        val saved = requireNotNull(JobStore.load(File(projects, plan.slug)))
        assertFalse("the job must not be marked finished", saved.finished)
        assertEquals(StepStatus.WAITING, saved.step("build")?.status)
        assertEquals(StepStatus.WAITING, saved.step("screen:home")?.status)
        assertNotNull(card.steps.firstOrNull { it.id == "build" }?.status)
        assertTrue(
            "the shell layout on disk must still bind the list",
            File(File(projects, plan.slug), "res/layout/activity_home.xml").readText().contains("@+id/list"),
        )
    }
}
