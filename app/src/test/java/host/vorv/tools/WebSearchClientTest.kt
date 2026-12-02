package host.vorv.tools

import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A-6: web_search's client must not follow a redirect to a host nothing
 * checked. A 3xx reaches the tool's `!isSuccessful` branch and is reported as
 * an HTTP failure; these assertions pin the client policy that branch relies on.
 */
class WebSearchClientTest {

    @Test
    fun `web_search does not follow redirects`() {
        val client = webSearchClient()
        assertFalse(
            "followRedirects would replay the search at an unchecked host",
            client.followRedirects,
        )
        assertFalse(
            "followSslRedirects would do the same across schemes",
            client.followSslRedirects,
        )
        assertSame(
            "the DNS guard must stay wired to the client",
            NetworkGuard.PublicDns,
            client.dns,
        )
    }

    @Test
    fun `web_search refuses a blocked host before opening a connection`() {
        val server = MockWebServer()
        server.start()
        try {
            // If the guard is gone, the request would be answered instead of
            // blocking, so this case fails rather than hanging.
            server.enqueue(MockResponse().setBody("{}").setHeader("Content-Type", "application/json"))
            // A LITERAL host, deliberately: MockWebServer.url() says "localhost",
            // which PublicDns already refuses, so that URL would pass even with
            // the interceptor deleted. OkHttp skips Dns for a literal, so only
            // the interceptor can refuse this one.
            val url = server.url("/search").newBuilder().host("127.0.0.1").build()
            val error = runCatching {
                webSearchClient().newCall(Request.Builder().url(url).build()).execute()
            }.exceptionOrNull()
            assertTrue(
                "the interceptor must run the guard before the request (got ${error?.javaClass?.simpleName})",
                error is java.net.UnknownHostException,
            )
            assertEquals("the blocked host must never be contacted", 0, server.requestCount)
        } finally {
            server.shutdown()
        }
    }
}
