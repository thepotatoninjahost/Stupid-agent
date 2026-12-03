package host.vorv.nativeapp

import android.content.pm.PackageInstaller
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #163 and A-62 (code review, Phase 2): the two rules the install path must not
 * lose — never replace this app, and never treat Android's "ask the user now"
 * callback as a failure.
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
}
