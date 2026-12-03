package host.vorv.nativeapp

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
}
