package host.vorv.tools

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import com.google.gson.JsonObject
import host.vorv.agent.ConsentDecision
import host.vorv.agent.ConsentPlan
import host.vorv.agent.ConsentRequest
import host.vorv.data.VorvPrefs
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

/**
 * Audit finding 11 (0.9.52): notify and schedule must show the owner the
 * five-line plan in plain words and wait for his yes before anything changes
 * his phone or app.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class NotifyPlanConsentTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
    private val sandbox = SandboxContext(context, ROOT)

    private fun plan(): JsonObject = JsonObject().apply {
        addProperty("what", "Post a phone notification")
        addProperty("why", "Tell you the report finished")
        addProperty("touches", "Android notification shade")
        addProperty("can_go_wrong", "A notification you did not expect")
        addProperty("proof", "The notification appears in the shade")
    }

    private fun notifyInput(text: String = "Report ready"): JsonObject = JsonObject().apply {
        addProperty("title", "Task done")
        addProperty("text", text)
        add("plan", plan())
    }

    private fun scheduleInput(title: String = "Call back"): JsonObject = JsonObject().apply {
        addProperty("title", title)
        addProperty("text", "Ring the owner")
        addProperty("minutes", 5)
        add("plan", plan())
    }

    @Before
    fun setUp() {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
    }

    @Test
    fun `notify schema requires the five-line plan`() {
        val schema = NotifyTool(context).schema()
        val props = schema.getAsJsonObject("properties")
        assertTrue("notify must advertise a plan field", props.has(ConsentPlan.FIELD))
        assertTrue(
            "notify must require the plan field",
            schema.getAsJsonArray("required").any { it.asString == ConsentPlan.FIELD },
        )
    }

    @Test
    fun `notify shows the plan and waits for the owner's yes`() = runBlocking {
        var shown: ConsentRequest? = null
        val result = NotifyTool(context).run(
            notifyInput(),
            ToolContext(
                taskId = "t-plan",
                iteration = 1,
                workspaceUri = null,
                decidePlan = { request -> shown = request; ConsentDecision.DENIED },
            ),
        )
        assertTrue("the plan dialog must have been opened", shown != null)
        assertTrue(shown!!.message.contains("What I want to do: Post a phone notification"))
        assertTrue(shown!!.message.contains("How I will prove it worked: The notification appears in the shade"))
        assertFalse("a denied notification must not run", result.ok)
        assertTrue("nothing may be posted without yes", shadowOf(manager).allNotifications.isEmpty())
    }

    @Test
    fun `notify posts only after the plan is allowed`() = runBlocking {
        var shown: ConsentRequest? = null
        val result = NotifyTool(context).run(
            notifyInput(),
            ToolContext(
                taskId = "t-plan-ok",
                iteration = 1,
                workspaceUri = null,
                decidePlan = { request -> shown = request; ConsentDecision.ALLOWED },
            ),
        )
        assertTrue("the plan dialog must have been opened", shown != null)
        assertTrue(result.ok)
        assertEquals(1, shadowOf(manager).allNotifications.size)
    }

    @Test
    fun `schedule schema requires the five-line plan`() {
        val tool = ScheduleTool(sandbox, ReminderRegistry(VorvPrefs(sandbox)))
        val schema = tool.schema()
        val props = schema.getAsJsonObject("properties")
        assertTrue("schedule must advertise a plan field", props.has(ConsentPlan.FIELD))
        assertTrue(
            "schedule must require the plan field",
            schema.getAsJsonArray("required").any { it.asString == ConsentPlan.FIELD },
        )
    }

    @Test
    fun `schedule does not enqueue a reminder when the plan is denied`() = runBlocking {
        val prefs = VorvPrefs(sandbox)
        prefs.setScheduledReminders("[]")
        val registry = ReminderRegistry(prefs)
        val tool = ScheduleTool(sandbox, registry)
        var shown: ConsentRequest? = null
        val result = tool.run(
            scheduleInput(),
            ToolContext(
                taskId = "sched-deny",
                iteration = 1,
                workspaceUri = null,
                decidePlan = { request -> shown = request; ConsentDecision.DENIED },
            ),
        )
        assertTrue("the plan dialog must have been opened", shown != null)
        assertTrue(shown!!.message.contains("What I want to do: Post a phone notification"))
        assertFalse("a denied reminder must not be scheduled", result.ok)
        assertTrue("nothing may be registered without yes", registry.peek(null).isEmpty())
        assertTrue("the stored registry must stay empty", prefs.scheduledReminders.first().trim() in setOf("", "[]"))
    }

    @Test
    fun `schedule registers the reminder after the plan is allowed`() = runBlocking {
        val prefs = VorvPrefs(sandbox)
        prefs.setScheduledReminders("[]")
        val registry = ReminderRegistry(prefs)
        val tool = ScheduleTool(sandbox, registry)
        val result = tool.run(
            scheduleInput(),
            ToolContext(
                taskId = "sched-ok",
                iteration = 1,
                workspaceUri = null,
                decidePlan = { ConsentDecision.ALLOWED },
            ),
        )
        assertTrue("allowed schedule must succeed: ${result.error}", result.ok)
        assertEquals(1, registry.peek(null).size)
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
        val ROOT: File = Files.createTempDirectory("vorv-notify-plan").toFile()
    }
}
