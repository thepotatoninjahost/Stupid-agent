package host.vorv.web

import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream

/**
 * 0.9.91: a page that FAILED to load must say so.
 *
 * The field failure: `browser_automate` extracted an empty body from a page
 * that never loaded and reported it as the page's text. The model then wrote
 * a fact the page had never given it, and the owner could not tell the
 * difference between "the page says nothing" and "the page never arrived".
 *
 * These tests drive the guarded client's own failure callbacks — the ones
 * the WebView calls — and check that each one reaches the tool with a
 * reason.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GuardedWebViewClientPageError091Test {

    private fun client(onPageError: (String) -> Unit) = GuardedWebViewClient(
        allow = { true },
        onBlocked = {},
        client = okhttp3.OkHttpClient(),
        onPageError = onPageError,
    )

    private fun mainFrame(url: String): WebResourceRequest = object : WebResourceRequest {
        override fun getUrl(): Uri = Uri.parse(url)
        override fun isForMainFrame(): Boolean = true
        override fun isRedirect(): Boolean = false
        override fun hasGesture(): Boolean = false
        override fun getMethod(): String = "GET"
        override fun getRequestHeaders(): MutableMap<String, String> = mutableMapOf()
    }

    private fun subFrame(url: String): WebResourceRequest = object : WebResourceRequest {
        override fun getUrl(): Uri = Uri.parse(url)
        override fun isForMainFrame(): Boolean = false
        override fun isRedirect(): Boolean = false
        override fun hasGesture(): Boolean = false
        override fun getMethod(): String = "GET"
        override fun getRequestHeaders(): MutableMap<String, String> = mutableMapOf()
    }

    @Test
    fun `an HTTP error on the main frame is reported with its status`() {
        val errors = mutableListOf<String>()
        val c = client { errors += it }
        val response = WebResourceResponse(
            "text/html", "utf-8", 404, "Not Found", emptyMap(),
            ByteArrayInputStream(ByteArray(0)),
        )
        c.onReceivedHttpError(null, mainFrame("http://example.com/x"), response)
        assertEquals("one reason", 1, errors.size)
        assertTrue("the reason must name the status: ${errors.single()}", errors.single().contains("404"))
    }

    @Test
    fun `an HTTP error on a sub-resource is not a page error`() {
        val errors = mutableListOf<String>()
        val c = client { errors += it }
        val response = WebResourceResponse(
            "text/html", "utf-8", 500, "Server Error", emptyMap(),
            ByteArrayInputStream(ByteArray(0)),
        )
        c.onReceivedHttpError(null, subFrame("http://example.com/x.png"), response)
        assertTrue("a failed image is not a failed page", errors.isEmpty())
    }

    @Test
    fun `a client with no page-error hook still works`() {
        // The hook is optional: other callers (the app harness) pass none.
        val c = GuardedWebViewClient(
            allow = { true },
            onBlocked = {},
            client = okhttp3.OkHttpClient(),
        )
        val response = WebResourceResponse(
            "text/html", "utf-8", 404, "Not Found", emptyMap(),
            ByteArrayInputStream(ByteArray(0)),
        )
        c.onReceivedHttpError(null, mainFrame("http://example.com/x"), response)
    }
}
