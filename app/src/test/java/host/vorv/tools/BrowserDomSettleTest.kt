package host.vorv.tools

import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 0.9.93: a page that renders its content after the load event extracted as
 * an empty string.
 *
 * `onPageFinished` fires when the load event fires, which on a React page
 * (GitHub among them) is before the text is in the DOM. The tool then
 * reported "the page has no content" for a page that had content.
 *
 * The extraction is retried for a few seconds, and when it never produces
 * anything the tool says so honestly rather than reporting an empty page.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class BrowserDomSettleTest {

    private val tool = BrowserAutomateTool(ApplicationProvider.getApplicationContext())

    @Test
    fun `text that appears late is picked up`() = runBlocking {
        var calls = 0
        val text = tool.awaitText {
            calls++
            if (calls < 3) "" else "the rendered text"
        }
        assertEquals("the rendered text", text)
        assertEquals("it must retry, not give up at once", 3, calls)
    }

    @Test
    fun `text that is already there is returned at once`() = runBlocking {
        var calls = 0
        val text = tool.awaitText {
            calls++
            "already here"
        }
        assertEquals("already here", text)
        assertEquals(1, calls)
    }

    @Test
    fun `a page that never renders gives up honestly`() = runBlocking {
        var calls = 0
        val text = tool.awaitText {
            calls++
            ""
        }
        assertEquals("", text)
        assertEquals(
            "it must give up after the bounded number of attempts",
            BrowserAutomateTool.DOM_WAIT_ATTEMPTS,
            calls,
        )
    }
}
