package host.vorv.nativeapp

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.view.accessibility.AccessibilityEvent
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Code review finding 164.
 *
 * `currentPackage` was set from the window event of ANY package, so the keyboard
 * or SystemUI appearing over the app under test looked like another app in front:
 * native_test then reported "the foreground is <keyboard>, it likely crashed" and
 * aborted a run that was working. An app the owner can switch to has a launcher
 * activity; a keyboard and a system panel do not.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class UiAutomationForegroundTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val underTest = "com.example.todo"

    private fun launchable(pkg: String) {
        val pm = shadowOf(context.packageManager)
        val main = ComponentName(pkg, "$pkg.MainActivity")
        pm.addActivityIfNotPresent(main)
        pm.addIntentFilterForActivity(
            main,
            IntentFilter(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) },
        )
    }

    private fun event(type: Int, from: String): AccessibilityEvent =
        AccessibilityEvent.obtain(type).apply {
            setPackageName(from)
            setClassName("android.app.Activity")
        }

    private val service = Robolectric.buildService(UiAutomationService::class.java).get()

    @After
    fun closeSession() {
        UiAutomationService.endSession()
    }

    @Test
    fun `a keyboard's window events do not replace the app under test`() {
        launchable(underTest)
        assertEquals(
            "the test must be able to tell an app from a keyboard",
            underTest,
            context.packageManager.getLaunchIntentForPackage(underTest)?.`package`,
        )
        UiAutomationService.beginSession(underTest)

        service.onAccessibilityEvent(event(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, underTest))
        assertEquals(underTest, UiAutomationService.foregroundPackage())

        service.onAccessibilityEvent(
            event(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, "com.google.android.inputmethod.latin"),
        )

        assertEquals(
            "the keyboard is not another app: it must not look like a crash and abort the run",
            underTest,
            UiAutomationService.foregroundPackage(),
        )
    }

    @Test
    fun `switching to another real app is still noticed`() {
        val other = "com.example.other"
        launchable(underTest)
        launchable(other)
        UiAutomationService.beginSession(underTest)

        service.onAccessibilityEvent(event(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, underTest))
        service.onAccessibilityEvent(event(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, other))

        assertEquals(
            "an app the owner can open must still be seen taking the foreground",
            other,
            UiAutomationService.foregroundPackage(),
        )
    }
}
