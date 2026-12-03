package host.vorv.nativeapp

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import host.vorv.R
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A-104 (code review, Phase 2): the sentence the owner reads when enabling the
 * service said it "never reads passwords or other apps", while the service can
 * read whatever is shown on the app under test — including a text field that
 * holds a password. The description now says what it can actually do.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class UiAutomationDescriptionTest {

    private fun description(): String =
        ApplicationProvider.getApplicationContext<Context>().getString(R.string.ui_automation_description)

    @Test
    fun `the description does not promise it can never see a password`() {
        val text = description()
        assertFalse(
            "no absolute 'never reads passwords' promise",
            text.contains("never reads passwords", ignoreCase = true),
        )
        assertFalse(
            "no claim that it reads nothing during a test",
            text.contains("reads nothing", ignoreCase = true),
        )
    }

    @Test
    fun `the description says what it reads and when it stops`() {
        val text = description()
        assertTrue("names the app under test's screen", text.contains("app's screen", ignoreCase = true))
        assertTrue("says it reads no other app", text.contains("no other app", ignoreCase = true))
        assertTrue("says the reading ends with the test", text.contains("stops when the test ends", ignoreCase = true))
    }
}
