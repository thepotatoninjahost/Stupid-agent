package host.vorv.tools

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonObject
import host.vorv.agent.ConsentDecision
import host.vorv.agent.ConsentPlan
import host.vorv.agent.ConsentRequest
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
 *
 * Now the dialog shows the model's five plan lines, and that bounded preview
 * is the FOLDED raw detail — not the question itself.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class AppIntentConsentTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()

    private fun plan() = JsonObject().apply {
        addProperty("what", "Open a page in the browser.")
        addProperty("why", "Show the owner the page they asked for.")
        addProperty("touches", "The browser app on this phone.")
        addProperty("can_go_wrong", "The page can be wrong or slow; nothing is changed.")
        addProperty("proof", "The browser opens on that page.")
    }

    private fun input(action: String, data: String) = JsonObject().apply {
        addProperty("action", action)
        addProperty("data", data)
        add(ConsentPlan.FIELD, plan())
    }

    @Test
    fun `a huge share shows a bounded preview and says what is hidden`() = runBlocking {
        val big = "x".repeat(1_000_000)
        val seen = mutableListOf<ConsentRequest>()
        val r = AppIntentTool(context).run(
            input("share", big),
            ToolContext(
                taskId = "t", iteration = 1, workspaceUri = null,
                decidePlan = { request -> seen += request; ConsentDecision.DENIED },
            ),
        )

        assertFalse("the owner denied it, so nothing was shared", r.ok)
        val request = seen.single()
        val raw = request.rawDetail
        assertTrue(
            "the raw preview must stay readable, was ${raw.length} chars",
            raw.length < MAX_SHARE_PREVIEW_CHARS + 500,
        )
        assertTrue(raw, raw.contains("${big.length - MAX_SHARE_PREVIEW_CHARS} more character(s)"))
        assertTrue(raw, raw.contains("not shown in this dialog"))
        assertEquals("the preview keeps the prefix", "x", raw.substringAfter("\"").take(1))
        assertTrue("the question is the plan", request.message.contains("What I want to do:"))
        assertFalse("the raw text is folded, not the question", request.message.contains(big))
    }

    @Test
    fun `a short share is shown in full, with no cut notice`() {
        val short = "hello world"
        val text = shareConsentText(short)
        assertTrue(text, text.contains("\"hello world\""))
        assertFalse(text, text.contains("characters"))
    }
}
