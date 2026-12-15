package host.vorv.tools

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonObject
import host.vorv.agent.ConsentDecision
import host.vorv.agent.ConsentPlan
import host.vorv.agent.ConsentRequest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32, 34], application = Application::class)
class NotifyConsentTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val title = "Task complete\nSecond title line"
    private val text = (1..40).joinToString("\n") { "Notification line $it" }
    private val plan get() = JsonObject().apply {
        addProperty("what", "Post a phone notification")
        addProperty("why", "Show the task result")
        addProperty("touches", "The phone notification shade")
        addProperty("can_go_wrong", "A notification you did not expect")
        addProperty("proof", "The notification appears in the shade")
    }

    private val input get() = JsonObject().apply {
        addProperty("title", title)
        addProperty("text", text)
        add("plan", plan)
    }

    private suspend fun run(confirm: (suspend (String) -> Boolean)?): ToolResult {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        return NotifyTool(context).run(input, ToolContext("test", 1, null, confirm))
    }

    @Test
    fun `missing bridge refuses without posting or creating a channel`() = runBlocking {
        val result = run(null)
        assertFalse(result.ok)
        assertEquals(
            "User confirmation bridge unavailable — refusing to post notification (fail closed).",
            result.error,
        )
        assertTrue(shadowOf(manager).allNotifications.isEmpty())
        assertNull(manager.getNotificationChannel("vorv_notify"))
    }

    @Test
    fun `denial shows full content and prevents posting`() = runBlocking {
        var calls = 0
        var shown: ConsentRequest? = null
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val result = NotifyTool(context).run(
            input,
            ToolContext(
                taskId = "test", iteration = 1, workspaceUri = null,
                decidePlan = { request ->
                    calls++
                    shown = request
                    assertTrue(request.message.contains("What I want to do: Post a phone notification"))
                    assertTrue(request.rawDetail.contains("Title:\n$title\n\nText:\n$text"))
                    assertTrue(shadowOf(manager).allNotifications.isEmpty())
                    ConsentDecision.DENIED
                },
            ),
        )
        assertEquals(1, calls)
        assertTrue(shown != null)
        assertFalse(result.ok)
        assertEquals("User DENIED the notification. It was not posted.", result.error)
        assertTrue(shadowOf(manager).allNotifications.isEmpty())
        assertNull(manager.getNotificationChannel("vorv_notify"))
    }

    /** A-201: an explicit JSON null must read as missing, not throw. */
    @Test
    fun `explicit null text is the missing-text failure`() = runBlocking {
        val input = JsonObject().apply {
            addProperty("title", "T")
            add("text", com.google.gson.JsonNull.INSTANCE)
            add("plan", plan)
        }
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val result = NotifyTool(context).run(input, ToolContext("test", 1, null, { true }))
        assertFalse(result.ok)
        assertEquals("missing text", result.error)
    }

    /** A-201: the blank-title default was never exercised. */
    @Test
    fun `a missing title falls back to Vorv`() = runBlocking {
        val input = JsonObject().apply {
            add("title", com.google.gson.JsonNull.INSTANCE)
            addProperty("text", "body")
            add("plan", plan)
        }
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val result = NotifyTool(context).run(input, ToolContext("test", 1, null, { true }))
        assertTrue(result.ok)
        val notification = shadowOf(manager).allNotifications.single()
        assertEquals("Vorv", notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
    }

    @Test
    fun `approval posts the content that was shown`() = runBlocking {
        var calls = 0
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val result = NotifyTool(context).run(
            input,
            ToolContext(
                taskId = "test", iteration = 1, workspaceUri = null,
                decidePlan = { request ->
                    calls++
                    assertTrue(request.message.contains("What I want to do: Post a phone notification"))
                    assertTrue(request.rawDetail.contains("Title:\n$title\n\nText:\n$text"))
                    assertTrue(shadowOf(manager).allNotifications.isEmpty())
                    ConsentDecision.ALLOWED
                },
            ),
        )
        assertTrue(result.ok)
        assertEquals(1, calls)
        val notification = shadowOf(manager).allNotifications.single()
        assertEquals(title, notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals(text, notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
    }
}
