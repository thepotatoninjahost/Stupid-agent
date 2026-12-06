package host.vorv.web

import android.app.Application
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonObject
import host.vorv.tools.BrowserAutomateTool
import host.vorv.tools.ToolContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Code review findings 157, 159 and 160.
 *
 * 157: one shared WebView kept every task's cookies and localStorage, so a site
 * browsed in one task answered with the session of another.
 *
 * 159: the proxied OkHttp Response was dropped while its body stream went to the
 * WebView, so the connection could be held until a finalizer ran.
 *
 * 160: the proxy rebuilt every request as a bare GET with no headers or body, so
 * a form POST or an XHR was replayed unauthenticated and empty.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BrowserProxyTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()

    /** withContext(Dispatchers.Main) in the tool runs inline, as on the real main thread. */
    @Before
    fun mainInline() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun resetMain() {
        Dispatchers.resetMain()
    }

    private fun bogusAction() = JsonObject().apply { addProperty("action", "no-such-action") }

    @Test
    fun `a new task does not inherit the previous task's cookies`() = runBlocking {
        val tool = BrowserAutomateTool(context)
        val cookies = CookieManager.getInstance()
        cookies.setCookie("https://example.com/", "session=previous-task")
        cookies.flush()
        assertEquals("session=previous-task", cookies.getCookie("https://example.com/"))

        tool.run(bogusAction(), ToolContext(taskId = "task-b", iteration = 1, workspaceUri = null))

        assertNull(
            "cookies set while browsing another task must not answer this one",
            cookies.getCookie("https://example.com/"),
        )
    }

    @Test
    fun `an allowed GET keeps its method and headers`() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody("proxied"))
        server.start()
        try {
            val guard = GuardedWebViewClient({ true }, {}, OkHttpClient())
            val response = guard.shouldInterceptRequest(
                null,
                FakeRequest(
                    server.url("/x").toString(),
                    "GET",
                    mapOf("Authorization" to "Bearer t", "X-Trace" to "abc"),
                ),
            )
            assertNotNull("an allowed GET must be proxied", response)
            assertEquals(200, response!!.statusCode)
            assertEquals("proxied", response.data.bufferedReader().use { it.readText() })

            val seen = server.takeRequest()
            assertEquals("GET", seen.method)
            assertEquals("Bearer t", seen.getHeader("Authorization"))
            assertEquals("abc", seen.getHeader("X-Trace"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `a request with a body is left to the WebView instead of becoming a GET`() {
        val server = MockWebServer()
        server.start()
        try {
            val guard = GuardedWebViewClient({ true }, {}, OkHttpClient())
            val response = guard.shouldInterceptRequest(
                null,
                FakeRequest(
                    server.url("/form").toString(),
                    "POST",
                    mapOf("Content-Type" to "application/x-www-form-urlencoded"),
                ),
            )
            assertNull(
                "shouldInterceptRequest never sees the body, so a POST cannot be proxied: " +
                    "the WebView must perform it (null) rather than a fabricated GET",
                response,
            )
            assertEquals("nothing may be sent on the WebView's behalf", 0, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `the proxied response is closed before the WebView gets it`() {
        val ends = CopyOnWriteArrayList<Call>()
        val client = OkHttpClient.Builder()
            .eventListener(object : EventListener() {
                override fun callEnd(call: Call) {
                    ends += call
                }
            })
            .build()
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody("hello"))
        server.start()
        try {
            val guard = GuardedWebViewClient({ true }, {}, client)
            val response = guard.shouldInterceptRequest(
                null,
                FakeRequest(server.url("/x").toString(), "GET", emptyMap()),
            )
            assertNotNull(response)
            assertEquals(
                "the proxied call must be finished and closed before the body is handed over",
                1,
                ends.size,
            )
            assertEquals("hello", response!!.data.bufferedReader().use { it.readText() })
        } finally {
            server.shutdown()
        }
    }

    /** WebResourceRequest exposes method and headers; it never carries the body. */
    private class FakeRequest(
        private val rawUrl: String,
        private val httpMethod: String,
        private val headers: Map<String, String>,
    ) : WebResourceRequest {
        override fun getUrl(): Uri = Uri.parse(rawUrl)
        override fun getMethod(): String = httpMethod
        override fun getRequestHeaders(): MutableMap<String, String> = HashMap(headers)
        override fun isForMainFrame(): Boolean = true
        override fun isRedirect(): Boolean = false
        override fun hasGesture(): Boolean = false
    }
}
