package host.vorv.web

import android.net.Uri
import android.webkit.WebResourceRequest
import host.vorv.tools.BrowserAutomateTool
import host.vorv.tools.NetworkGuard
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

/**
 * H-3 (code review, 2026-11): the web harness that runs a project's own app
 * never checked sub-resource requests, so a page under test could fetch any
 * host. These tests pin the two predicates — the harness's origin rule and
 * `browser_automate`'s guard — and the shared client that enforces them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GuardedWebViewClientTest {

    private val base = Uri.parse("http://127.0.0.1:4321/")

    // ------------------------------------------------- harness origin predicate

    @Test
    fun `same origin sub-resources are allowed`() {
        assertTrue(LocalAppOrigin.allows(Uri.parse("http://127.0.0.1:4321/app.js"), base))
        assertTrue(LocalAppOrigin.allows(Uri.parse("http://127.0.0.1:4321/css/a.css?v=2"), base))
    }

    @Test
    fun `another host or port is refused`() {
        assertFalse(LocalAppOrigin.allows(Uri.parse("http://10.0.0.1/x.png"), base))
        assertFalse(LocalAppOrigin.allows(Uri.parse("http://127.0.0.1:9999/x"), base))
        assertFalse(LocalAppOrigin.allows(Uri.parse("https://127.0.0.1:4322/app.js"), base))
    }

    @Test
    fun `the userinfo trick does not pass for the app origin`() {
        // startsWith("http://127.0.0.1:4321") would pass this and download from evil.example.
        val url = Uri.parse("http://127.0.0.1:4321@evil.example/x")
        assertEquals("evil.example", url.host)
        assertFalse(LocalAppOrigin.allows(url, base))
    }

    @Test
    fun `local schemes a page may use are left to the page`() {
        for (raw in listOf("data:text/plain,hi", "blob:http://127.0.0.1:4321/abc", "about:blank")) {
            assertTrue(raw, LocalAppOrigin.allows(Uri.parse(raw), base))
        }
    }

    @Test
    fun `the same host and port on another scheme is a different origin`() {
        // #161: the old rule compared only host and port, so an https URL on
        // the same host and port counted as the http app's own origin.
        assertFalse(
            "https://127.0.0.1:4321 is not the http harness origin",
            LocalAppOrigin.allows(Uri.parse("https://127.0.0.1:4321/app.js"), base),
        )
        val httpsBase = Uri.parse("https://127.0.0.1:4321/")
        assertFalse(
            "http against an https origin is a scheme downgrade",
            LocalAppOrigin.allows(Uri.parse("http://127.0.0.1:4321/app.js"), httpsBase),
        )
        assertTrue(
            "the matching scheme is still the app's origin",
            LocalAppOrigin.allows(Uri.parse("https://127.0.0.1:4321/app.js"), httpsBase),
        )
    }

    @Test
    fun `schemes that reach the file system or another app are refused`() {
        // #161: these were allowed because they are not http(s); the harness's
        // WebView settings were the only barrier. The origin rule must say no.
        for (raw in listOf(
            "file:///data/data/host.vorv/files/secret",
            "content://com.android.providers.media.documents/document/1",
            "intent://scan/#Intent;scheme=zxing;end",
        )) {
            assertFalse(raw, LocalAppOrigin.allows(Uri.parse(raw), base))
        }
    }

    @Test
    fun `a url without a scheme is not the app origin`() {
        assertFalse(LocalAppOrigin.allows(Uri.parse("//127.0.0.1:4321/x"), base))
    }

    // ------------------------------------------- browser_automate's own predicate

    @Test
    fun `browser_automate still refuses non-http schemes and private hosts`() {
        val tool = BrowserAutomateTool(RuntimeEnvironment.getApplication())
        assertFalse(tool.checkAllowed(Uri.parse("data:text/plain,hi")))
        assertFalse(tool.checkAllowed(Uri.parse("blob:http://x/y")))
        // NetworkGuard refuses loopback: unchanged behaviour, checked here so
        // the extraction did not quietly loosen it.
        assertFalse(tool.checkAllowed(Uri.parse("http://127.0.0.1:4321/app.js")))
        assertFalse(tool.checkAllowed(Uri.parse("http://169.254.169.254/latest/meta-data/")))
    }

    @Test
    fun `scheme-relative urls are refused by browser_automate`() {
        val tool = BrowserAutomateTool(RuntimeEnvironment.getApplication())
        // A-11: `Uri.parse("//host/path")` has no scheme; the old condition made
        // `scheme != null` part of the pass test, so this slipped through.
        assertFalse(tool.checkAllowed(Uri.parse("//example.com/x")))
    }

    @Test
    fun `browser_automate proxy client hands redirect hops to the guard`() {
        val tool = BrowserAutomateTool(RuntimeEnvironment.getApplication())
        assertFalse(
            "A-9: OkHttp must not follow a redirect the guard never sees",
            tool.proxyClient.followRedirects,
        )
        assertFalse(
            "A-9: the same for https-to-http hops",
            tool.proxyClient.followSslRedirects,
        )
        assertSame(
            "the proxy still resolves through the checked DNS",
            NetworkGuard.PublicDns,
            tool.proxyClient.dns,
        )
    }

    // ---------------------------------------------------------- shared client

    @Test
    fun `a blocked sub-resource gets an honest 403 and names the host`() {
        val recorded = mutableListOf<String>()
        val client = GuardedWebViewClient(
            allow = { url -> LocalAppOrigin.allows(url, base) },
            onBlocked = { recorded += it },
            client = okhttp3.OkHttpClient(),
        )
        val response = client.shouldInterceptRequest(v(), request("http://evil.example/x.png"))
        assertNotNull("a blocked request must never return null (that lets it through)", response)
        response!!
        assertEquals(403, response.statusCode)
        assertEquals("Blocked", response.reasonPhrase)
        val body = response.data.bufferedReader().readText()
        assertEquals("blocked by Vorv network guard", body)
        assertEquals(listOf("http://evil.example/x.png"), recorded)
        assertTrue(recorded.first().contains("evil.example"))
    }

    @Test
    fun `a blocked navigation is cancelled`() {
        val toolLike = GuardedWebViewClient(
            allow = { false },
            onBlocked = {},
            client = okhttp3.OkHttpClient(),
        )
        assertTrue(toolLike.shouldOverrideUrlLoading(v(), request("http://10.0.0.1/")))
        val permissive = GuardedWebViewClient(
            allow = { true },
            onBlocked = {},
            client = okhttp3.OkHttpClient(),
        )
        assertFalse(permissive.shouldOverrideUrlLoading(v(), request("http://10.0.0.1/")))
    }

    @Test
    fun `a missing request is not treated as blocked`() {
        val client = GuardedWebViewClient(
            allow = { false },
            onBlocked = {},
            client = okhttp3.OkHttpClient(),
        )
        assertEquals(null, client.shouldInterceptRequest(v(), null as WebResourceRequest?))
        assertFalse(client.shouldOverrideUrlLoading(v(), null as WebResourceRequest?))
    }

    // ---------------------------------------- A-9: redirect hops use the policy

    @Test
    fun `a redirect the policy refuses is not followed`() {
        val server = MockWebServer()
        server.start()
        try {
            val origin = Uri.parse(server.url("/").toString())
            val blocked = mutableListOf<String>()
            val client = GuardedWebViewClient(
                allow = { target -> target.host == origin.host && target.port == origin.port },
                onBlocked = { blocked += it },
                client = OkHttpClient.Builder()
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .connectTimeout(1, TimeUnit.SECONDS)
                    .readTimeout(1, TimeUnit.SECONDS)
                    .build(),
            )
            server.enqueue(
                MockResponse().setResponseCode(302)
                    .setHeader("Location", "http://169.254.169.254/latest/meta-data/"),
            )
            val response = client.shouldInterceptRequest(
                v(), request(server.url("/start").toString()),
            )
            assertNotNull("a refused redirect must produce a response, not a fallback", response)
            assertEquals(403, response!!.statusCode)
            assertTrue(
                "the redirect target is the URL the policy saw",
                blocked.single().contains("169.254.169.254"),
            )
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `a redirect the policy allows is followed`() {
        val server = MockWebServer()
        server.start()
        try {
            val origin = Uri.parse(server.url("/").toString())
            val client = GuardedWebViewClient(
                allow = { target -> target.host == origin.host && target.port == origin.port },
                onBlocked = {},
                client = OkHttpClient.Builder()
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .connectTimeout(1, TimeUnit.SECONDS)
                    .readTimeout(1, TimeUnit.SECONDS)
                    .build(),
            )
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/next"))
            server.enqueue(MockResponse().setBody("ok").setHeader("Content-Type", "text/plain"))
            val response = client.shouldInterceptRequest(
                v(), request(server.url("/start").toString()),
            )
            assertNotNull(response)
            assertEquals(200, response!!.statusCode)
            assertEquals("ok", response.data.bufferedReader().readText())
        } finally {
            server.shutdown()
        }
    }

    // ------------------------------- A-10: a proxy failure is not a free pass

    @Test
    fun `a proxy failure is a 502, never a WebView refetch`() {
        val client = GuardedWebViewClient(
            allow = { true },
            onBlocked = {},
            // Deterministic proxy failure: no socket, no port assumptions.
            client = OkHttpClient.Builder()
                .addInterceptor { throw java.io.IOException("proxy boom") }
                .build(),
        )
        val response = client.shouldInterceptRequest(v(), request("http://127.0.0.1:1/x"))
        assertNotNull("a failed proxy must answer, not return null", response)
        assertEquals(502, response!!.statusCode)
        assertTrue(
            "the body must say the request was not forwarded",
            response.data.bufferedReader().readText().contains("not forwarded"),
        )
    }

    @Test
    fun `non-http resources are left to the WebView`() {
        val client = GuardedWebViewClient(
            allow = { true },
            onBlocked = {},
            client = OkHttpClient(),
        )
        assertEquals(
            "data: and blob: never touch the network, so they are not proxy failures",
            null,
            client.shouldInterceptRequest(v(), request("data:text/plain,hi")),
        )
    }

    // ---------------------------------------------------------------- plumbing

    private fun v(): android.webkit.WebView? = null

    private fun request(url: String): WebResourceRequest = object : WebResourceRequest {
        override fun getUrl(): Uri = Uri.parse(url)
        override fun isForMainFrame(): Boolean = false
        override fun isRedirect(): Boolean = false
        override fun hasGesture(): Boolean = false
        override fun getMethod(): String = "GET"
        override fun getRequestHeaders(): MutableMap<String, String> = mutableMapOf()
    }
}
