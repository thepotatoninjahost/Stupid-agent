package host.vorv.tools

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import com.google.gson.JsonObject
import host.vorv.agent.ConsentDecision
import host.vorv.data.VorvPrefs
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

/**
 * Extra fault in audit finding 11 (0.9.52): two reminders requested in the
 * same reply share taskId+iteration, so the second REPLACEd the first.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ScheduleCollisionTest {

    private val base = ApplicationProvider.getApplicationContext<Application>()
    private val sandbox = SandboxContext(base, ROOT)
    private val ctx = ToolContext(
        taskId = "same-task",
        iteration = 1,
        workspaceUri = null,
        decidePlan = { ConsentDecision.ALLOWED },
    )

    private fun input(title: String) = JsonObject().apply {
        addProperty("title", title)
        addProperty("text", "Reminder text")
        addProperty("minutes", 5)
        add("plan", JsonObject().apply {
            addProperty("what", "Schedule a reminder")
            addProperty("why", "Remind the owner")
            addProperty("touches", "WorkManager reminders")
            addProperty("can_go_wrong", "A reminder at the wrong time")
            addProperty("proof", "The reminder is listed as pending")
        })
    }

    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(base)
        runBlocking { VorvPrefs(sandbox).setScheduledReminders("[]") }
    }

    @Test
    fun `two reminders from the same reply get distinct work names`() = runBlocking {
        val prefs = VorvPrefs(sandbox)
        val registry = ReminderRegistry(prefs)
        val tool = ScheduleTool(sandbox, registry)

        val first = tool.run(input("First reminder"), ctx)
        val second = tool.run(input("Second reminder"), ctx)

        assertTrue("first schedule failed: ${first.error}", first.ok)
        assertTrue("second schedule failed: ${second.error}", second.ok)
        val entries = registry.peek(null)
        assertEquals("both reminders must stay registered", 2, entries.size)
        assertNotEquals(
            "two reminders in one reply must not share a WorkManager name",
            entries[0].name,
            entries[1].name,
        )
    }

    private class SandboxContext(base: Context, private val root: File) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = dir("files")
        override fun getNoBackupFilesDir(): File = dir("no_backup")
        override fun getCacheDir(): File = dir("cache")
        override fun getDir(name: String, mode: Int): File = dir("app_$name")
        override fun getDatabasePath(name: String): File = dir("databases").resolve(name)
        private fun dir(name: String): File = File(root, name).apply { mkdirs() }
    }

    private companion object {
        val ROOT: File = Files.createTempDirectory("vorv-schedule-collision").toFile()
    }
}
