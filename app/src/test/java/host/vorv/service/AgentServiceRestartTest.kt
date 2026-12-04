package host.vorv.service

import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * #175: START_STICKY plus a null intent is Android restarting the service
 * after the process died. The task it reported on is gone too, and nothing
 * ever sends ACTION_STOP for that phantom run: the old code posted a
 * permanent, undismissable "Vorv is thinking…" notification with no task.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class AgentServiceRestartTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `a null intent restart stops instead of posting a phantom task`() {
        val controller = Robolectric.buildService(AgentService::class.java).create()
        val service = controller.get()

        val result = service.onStartCommand(null, 0, 1)

        assertEquals(
            "a restart with no intent has no task to report and must not be restarted again",
            Service.START_NOT_STICKY,
            result,
        )
        assertTrue(
            "no notification for a task that no longer exists",
            notifications(service).isEmpty(),
        )
        assertTrue("the phantom service stops itself", shadowOf(service).isStoppedBySelf)
        controller.destroy()
    }

    @Test
    fun `an explicit start still posts the task notification`() {
        val controller = Robolectric.buildService(AgentService::class.java).create()
        val service = controller.get()
        val intent = Intent(context, AgentService::class.java).apply {
            action = AgentService.ACTION_START
            putExtra(AgentService.EXTRA_TITLE, "Working")
        }

        val result = service.onStartCommand(intent, 0, 2)

        assertEquals(Service.START_STICKY, result)
        assertTrue(
            "a real task still gets its status notification",
            notifications(service).isNotEmpty(),
        )
        controller.destroy()
    }

    private fun notifications(service: AgentService) =
        shadowOf(service.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .allNotifications
}
