package host.vorv.service

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.os.PowerManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * docs/RULES.md: "it must reach him on his phone when a task finishes AND when
 * it is stuck and needs an answer from him, even if the app is closed."
 *
 * These tests run with NO Activity started — the app is not on screen — which
 * is the case the rule is about. They pin the words, the one-per-ending rule,
 * the setting, and the honest answer when Android will not show it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class FinishNoticeTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val nm =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    @Before
    fun setUp() {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun notice(
        id: String = "task-1",
        outcome: FinishOutcome = FinishOutcome.FINISHED,
        line: String = "Release build passes now.",
    ) = FinishNotice(
        taskId = id,
        taskName = "Fix the build",
        outcome = outcome,
        line = line,
    )

    private fun title(n: Notification) =
        n.extras.getCharSequence(Notification.EXTRA_TITLE).toString()

    private fun text(n: Notification) =
        n.extras.getCharSequence(Notification.EXTRA_TEXT).toString()

    @Test
    fun `the internal uncited marker never reaches the notification body`() {
        // 0.9.54 real screen: the background task notification preview read
        // "[uncited] word1 word2 word3..." — the chat chip marker leaked into
        // the system shade.
        val body = FinishNotifier.bodyOf(notice(line = "[uncited] The build finished."))
        assertEquals("The build finished.", body)
    }

    @Test
    fun `a finished task while Vorv is hidden posts one notice with its name, ending and result`() {
        val result = FinishNotifier.post(context, notice(), enabled = true, appVisible = false)

        assertEquals(PostResult.POSTED, result)
        val shown = shadowOf(nm).allNotifications
        assertEquals("one ending is one notification", 1, shown.size)
        assertEquals("Fix the build — finished", title(shown.single()))
        assertEquals("Release build passes now.", text(shown.single()))
    }

    @Test
    fun `a task that stops to ask says it needs him`() {
        FinishNotifier.post(
            context,
            notice(
                outcome = FinishOutcome.NEEDS_YOU,
                line = "May I run ./gradlew assembleRelease?",
            ),
            enabled = true,
            appVisible = false,
        )

        val shown = shadowOf(nm).allNotifications.single()
        assertEquals("Fix the build — needs you", title(shown))
        assertTrue(
            "the body must say he has to answer: ${text(shown)}",
            text(shown).startsWith("Vorv is waiting for your answer:"),
        )
        assertTrue(text(shown).contains("./gradlew assembleRelease"))
    }

    @Test
    fun `a failed task says how it failed`() {
        FinishNotifier.post(
            context,
            notice(outcome = FinishOutcome.FAILED, line = "The build tool timed out."),
            enabled = true,
            appVisible = false,
        )

        assertEquals(
            "Fix the build — failed",
            title(shadowOf(nm).allNotifications.single()),
        )
    }

    @Test
    fun `setting off posts nothing`() {
        val result = FinishNotifier.post(context, notice(), enabled = false, appVisible = false)

        assertEquals(PostResult.OFF, result)
        assertTrue("nothing may be posted", shadowOf(nm).allNotifications.isEmpty())
    }

    @Test
    fun `Vorv on screen does not post`() {
        val result = FinishNotifier.post(context, notice(), enabled = true, appVisible = true)

        assertEquals(PostResult.ON_SCREEN, result)
        assertTrue("he is looking at the answer", shadowOf(nm).allNotifications.isEmpty())
    }

    @Test
    fun `nothing is posted twice for one ending`() {
        val first = FinishNotifier.post(context, notice(), enabled = true, appVisible = false)
        val second = FinishNotifier.post(context, notice(), enabled = true, appVisible = false)

        assertEquals(PostResult.POSTED, first)
        assertEquals(PostResult.ALREADY, second)
        assertEquals(1, shadowOf(nm).allNotifications.size)
    }

    @Test
    fun `needs him and finished for one task are two different messages`() {
        FinishNotifier.post(
            context, notice(outcome = FinishOutcome.NEEDS_YOU, line = "May I install it?"),
            enabled = true, appVisible = false,
        )
        FinishNotifier.post(
            context, notice(outcome = FinishOutcome.FINISHED), enabled = true, appVisible = false,
        )

        assertEquals(2, shadowOf(nm).allNotifications.size)
    }

    @Test
    fun `without the Android 13 permission nothing is posted and Vorv says so in the app`() {
        shadowOf(context).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)

        val result = FinishNotifier.post(context, notice(), enabled = true, appVisible = false)

        assertEquals(PostResult.NOT_ALLOWED, result)
        assertTrue(shadowOf(nm).allNotifications.isEmpty())
        val warning = FinishNotifier.deliveryWarning(context)
        assertNotNull("the app must say the message cannot arrive", warning)
        assertTrue(
            "the warning must name Android's permission: $warning",
            warning!!.contains("Android has not allowed"),
        )
    }

    @Test
    fun `battery saver is reported as may-be-held, never as delivered`() {
        val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        shadowOf(power).setIsPowerSaveMode(true)

        val result = FinishNotifier.post(context, notice(), enabled = true, appVisible = false)

        assertEquals(PostResult.MAY_BE_HELD, result)
        assertEquals("it is still posted, so it may arrive later", 1, shadowOf(nm).allNotifications.size)
        val warning = FinishNotifier.deliveryWarning(context)
        assertTrue(
            "the app must say the message may be held while asleep: $warning",
            warning != null && warning.contains("asleep"),
        )
    }

    @Test
    fun `the finish channel exists at high importance and opens the app`() {
        FinishNotifier.post(context, notice(), enabled = true, appVisible = false)

        val channel = nm.getNotificationChannel(FinishNotifier.CHANNEL_ID)
        assertNotNull("the finish channel must exist", channel)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, channel!!.importance)
        val shown = shadowOf(nm).allNotifications.single()
        assertNotNull("tapping it must open Vorv", shown.contentIntent)
    }

    @Test
    fun `the task name is cut to one short line`() {
        val long = FinishNotice(
            taskId = "task-2",
            taskName = ("Fix the release build and then push it to GitHub " +
                "and also update the changelog ").repeat(3),
            outcome = FinishOutcome.FINISHED,
            line = "Done.",
        )
        FinishNotifier.post(context, long, enabled = true, appVisible = false)

        val shown = title(shadowOf(nm).allNotifications.single())
        assertTrue("the title must stay short: $shown", shown.length <= 60)
        assertTrue("no newline in a title: $shown", !shown.contains("\n"))
    }

    @Test
    fun `the result line is one line, even when the answer is long`() {
        FinishNotifier.post(
            context,
            notice(line = "First line of the answer.\nSecond line.\nThird line."),
            enabled = true,
            appVisible = false,
        )

        assertEquals(
            "First line of the answer.",
            text(shadowOf(nm).allNotifications.single()),
        )
    }
}
