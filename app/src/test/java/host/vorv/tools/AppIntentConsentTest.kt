package host.vorv.tools

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonObject
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * #89: app_intent interpolated the FULL share text into the consent dialog.
 * A megabyte-long "share" produced a dialog nobody could read (and that the
 * owner had to approve blind). The preview is bounded and says how much more
 * will be shared; the full text still goes to the target app.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class AppIntentConsentTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun `a huge share shows a bounded preview and says what is hidden`() = runBlocking {
        val big = "x".repeat(1_000_000)
        val seen = mutableListOf<String>()
        val r = AppIntentTool(context).run(
            JsonObject().apply {
                addProperty("action", "share")
                addProperty("data", big)
            },
            ToolContext(taskId = "t", iteration = 1, workspaceUri = null, confirm = { seen += it; false }),
        )

        assertFalse("the owner denied it, so nothing was shared", r.ok)
        val dialog = seen.single()
        assertTrue(
            "the consent dialog must stay readable, was ${dialog.length} chars",
            dialog.length < MAX_SHARE_PREVIEW_CHARS + 500,
        )
        assertTrue(dialog, dialog.contains("${big.length - MAX_SHARE_PREVIEW_CHARS} more character(s)"))
        assertTrue(dialog, dialog.contains("not shown in this dialog"))
        assertEquals("the dialog keeps the preview prefix", "x", dialog.substringAfter("\"").take(1))
    }

    @Test
    fun `a short share is shown in full, with no cut notice`() {
        val short = "hello world"
        val text = shareConsentText(short)
        assertTrue(text, text.contains("\"hello world\""))
        assertFalse(text, text.contains("characters"))
    }
}
