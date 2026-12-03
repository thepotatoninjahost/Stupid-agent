package host.vorv.nativeapp

import android.content.pm.PackageInstaller
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #163 and A-62 (code review, Phase 2): the rules the install path must not
 * lose — never replace this app, never treat Android's "ask the user now"
 * callback as a failure, and never let the system's short clock (or its cleanup)
 * throw away an install the owner is still approving.
 */
class AppInstallerTest {

    @Test
    fun `installing an APK over Vorv itself is refused`() {
        assertTrue(
            "a project declaring this app's package would replace it",
            AppInstaller.installsOverSelf("host.vorv", "host.vorv"),
        )
        assertFalse(
            "another package is not the running app",
            AppInstaller.installsOverSelf("com.example.todo", "host.vorv"),
        )
        assertFalse(
            "an unreadable package name cannot be judged",
            AppInstaller.installsOverSelf(null, "host.vorv"),
        )
        assertFalse(
            "the verified self-update path is the one exception",
            AppInstaller.installsOverSelf("host.vorv", "host.vorv", allowSelfReplace = true),
        )
    }

    @Test
    fun `the installer's pending user action is not a failure`() {
        // https://developer.android.com/reference/android/content/pm/PackageInstaller
        // STATUS_PENDING_USER_ACTION: "You can launch the intent activity
        // described by Intent.EXTRA_INTENT to involve the user and continue."
        assertEquals(
            InstallVerdict.PendingUserAction,
            installVerdict(PackageInstaller.STATUS_PENDING_USER_ACTION),
        )
        assertEquals(
            InstallVerdict.Success,
            installVerdict(PackageInstaller.STATUS_SUCCESS),
        )
        assertEquals(
            InstallVerdict.Failure,
            installVerdict(PackageInstaller.STATUS_FAILURE),
        )
        assertEquals(
            "an absent status is a failure",
            InstallVerdict.Failure,
            installVerdict(-1 - 100),
        )
    }

    @Test
    fun `the user's decision has its own longer budget`() {
        val waits = InstallWait()
        assertEquals(
            "the system keeps the short verdict budget",
            AppInstaller.INSTALL_VERDICT_TIMEOUT_MS,
            waits.budgetMs,
        )
        waits.userActionShown()
        assertEquals(
            "the dialog is answered by a person, not by the system",
            AppInstaller.INSTALL_USER_ACTION_TIMEOUT_MS,
            waits.budgetMs,
        )
        assertTrue(
            "the user-action phase must outlast the system's",
            AppInstaller.INSTALL_USER_ACTION_TIMEOUT_MS > AppInstaller.INSTALL_VERDICT_TIMEOUT_MS,
        )
    }

    @Test
    fun `the 60s clock cannot expire while the approval dialog is up`() = runTest {
        val waits = InstallWait()
        val events = Channel<InstallEvent>(Channel.UNLIMITED)
        val waiting = async { awaitInstallOutcome(waits) { events.receive() } }
        runCurrent()

        advanceTimeBy(30_000L)               // the system used half its budget
        events.send(InstallEvent.NeedsUser)  // then handed the install to the owner
        runCurrent()
        assertTrue("the dialog is up", waits.dialogShown)
        assertFalse("no verdict yet", waiting.isCompleted)

        // 30 s + 269 s = 299 s: far past the old 60 s verdict budget, still
        // inside the owner's own budget.
        advanceTimeBy(AppInstaller.INSTALL_USER_ACTION_TIMEOUT_MS - 31_000L)
        runCurrent()
        assertFalse("a person still has time to answer", waiting.isCompleted)

        events.send(InstallEvent.Finished(true, ""))
        runCurrent()
        assertTrue("the approved install is reported as installed", waiting.await().first)
    }

    @Test
    fun `a dialog left unanswered times out without abandoning the install`() = runTest {
        val waits = InstallWait()
        val events = Channel<InstallEvent>(Channel.UNLIMITED)
        val waiting = async { awaitInstallOutcome(waits) { events.receive() } }
        runCurrent()
        events.send(InstallEvent.NeedsUser)
        runCurrent()

        advanceTimeBy(AppInstaller.INSTALL_USER_ACTION_TIMEOUT_MS + 1_000L)
        val (ok, detail) = waiting.await()
        assertFalse(ok)
        assertTrue("the dialog is named: $detail", detail.contains("still open"))
        assertTrue("the message must not claim abandonment", detail.contains("not abandoned"))
        assertFalse("the session stays valid for the owner's answer", waits.shouldAbandon())
    }

    @Test
    fun `a session is never abandoned while the installer's dialog is up`() {
        val waits = InstallWait()
        assertTrue("a silent installer with no dialog is released", waits.shouldAbandon())
        waits.userActionShown()
        assertFalse("abandoning would destroy what the owner is approving", waits.shouldAbandon())
        waits.finish()
        assertFalse("a finished install needs no cleanup", waits.shouldAbandon())
    }

    @Test
    fun `a silent system installer is still abandoned with an honest reason`() {
        val waits = InstallWait()
        assertTrue(waits.shouldAbandon())
        assertTrue(
            "the timeout says the install was abandoned",
            installWaitTimeoutDetail(waits.phase).contains("abandoned"),
        )
    }
}
