package host.vorv.tools

import android.net.Uri
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import androidx.test.core.app.ApplicationProvider
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 0.9.93: two browser failures were reported as successes.
 *
 * 1. The proxy's exception was swallowed into "proxy failed; the request was
 *    not forwarded", so a DNS refusal, a TLS failure and a read timeout were
 *    indistinguishable and nobody could tell what to fix.
 *
 * 2. The temporary completion client installed during a page load delegated
 *    only the navigation callbacks. The guard's error callbacks — the ones
 *    that say "the page did not load" — were dropped, so a page the proxy
 *    refused with a 502 "loaded" successfully and its refusal body was then
 *    extracted as if it were the page's content.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class BrowserFailureHonestyTest {

    private val tool = BrowserAutomateTool(ApplicationProvider.getApplicationContext())

    @Test
    fun `a proxy failure names its cause`() {
        val client = host.vorv.web.GuardedWebViewClient(
            allow = { true },
            onBlocked = {},
            client = OkHttpClient.Builder()
                .addInterceptor { throw java.net.UnknownHostException("no such host") }
                .build(),
        )
        val response = client.shouldInterceptRequest(null, request("http://example.com/x"))
        assertEquals(502, response!!.statusCode)
        val body = response.data.bufferedReader().readText()
        assertTrue(
            "the cause must be named: $body",
            body.contains("UnknownHostException") && body.contains("no such host"),
        )
    }

    @Test
    fun `the completion client forwards the page-error callback`() {
        val errors = mutableListOf<String>()
        val guard = host.vorv.web.GuardedWebViewClient(
            allow = { true },
            onBlocked = {},
            client = OkHttpClient(),
            onPageError = { errors += it },
        )
        val client = tool.completionClient(guard) { }
        client.onReceivedError(
            null,
            mainFrameRequest("http://example.com/x"),
            error("net::ERR_NAME_NOT_RESOLVED"),
        )
        assertTrue("the guard must hear about the failure: $errors", errors.isNotEmpty())
        assertTrue(
            "the reason must survive: $errors",
            errors.single().contains("ERR_NAME_NOT_RESOLVED"),
        )
    }

    @Test
    fun `the completion client forwards an http error`() {
        val errors = mutableListOf<String>()
        val guard = host.vorv.web.GuardedWebViewClient(
            allow = { true },
            onBlocked = {},
            client = OkHttpClient(),
            onPageError = { errors += it },
        )
        val client = tool.completionClient(guard) { }
        client.onReceivedHttpError(
            null,
            mainFrameRequest("http://example.com/x"),
            WebResourceResponse("text/plain", "utf-8", 502, "Proxy failed", emptyMap(), null),
        )
        assertTrue("the guard must hear about the 502: $errors", errors.isNotEmpty())
        assertTrue("the status must survive: $errors", errors.single().contains("502"))
    }

    @Test
    fun `the completion client still reports the load as finished`() {
        var finished = 0
        val guard = host.vorv.web.GuardedWebViewClient(
            allow = { true },
            onBlocked = {},
            client = OkHttpClient(),
        )
        val client = tool.completionClient(guard) { finished++ }
        client.onPageFinished(null, "http://example.com/x")
        assertEquals(1, finished)
    }

    private fun request(url: String): WebResourceRequest = object : WebResourceRequest {
        override fun getUrl(): Uri = Uri.parse(url)
        override fun isForMainFrame(): Boolean = false
        override fun isRedirect(): Boolean = false
        override fun hasGesture(): Boolean = false
        override fun getMethod(): String = "GET"
        override fun getRequestHeaders(): MutableMap<String, String> = mutableMapOf()
    }

    private fun mainFrameRequest(url: String): WebResourceRequest = object : WebResourceRequest {
        override fun getUrl(): Uri = Uri.parse(url)
        override fun isForMainFrame(): Boolean = true
        override fun isRedirect(): Boolean = false
        override fun hasGesture(): Boolean = false
        override fun getMethod(): String = "GET"
        override fun getRequestHeaders(): MutableMap<String, String> = mutableMapOf()
    }

    private fun error(description: String): WebResourceError =
        android.webkit.FakeWebResourceError(-2, description)
}
