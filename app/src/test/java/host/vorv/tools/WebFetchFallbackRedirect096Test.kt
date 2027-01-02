package host.vorv.tools

import com.google.gson.JsonObject
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 0.9.96: `web_fetch` answered 404 for every raw GitHub URL.
 *
 * The raw host 404s, so the tool tried the other GitHub route
 * (`github.com/<owner>/<repo>/raw/<ref>/<path>`). That route answers **302**
 * to the raw host — and the fallback made ONE request with redirects
 * disabled. The 302 was not "successful", so the fallback was thrown away and
 * the original 404 stood: GitHub source could not be read at all.
 *
 * The fallback must follow its redirect under the SAME policy as the main
 * path: every hop host-checked before it is requested, the chain capped.
 */
class WebFetchFallbackRedirect096Test {

    private lateinit var server: MockWebServer

    @Before fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After fun tearDown() {
        server.shutdown()
    }

    private fun tool(): WebFetchTool = WebFetchTool(
        client = OkHttpClient(),
        checkHost = {},
        rawGitHubHost = server.hostName,
        githubBase = server.url("/").toString().trimEnd('/'),
    )

    @Test
    fun `the raw host 404 falls back to the other route and follows its redirect`() {
        // 1) the raw host answers 404
        server.enqueue(MockResponse().setResponseCode(404))
        // 2) the other route answers 302 to the raw file
        server.enqueue(
            MockResponse().setResponseCode(302).setHeader("Location", "/raw/final.txt"),
        )
        // 3) the raw file answers 200 with the file
        server.enqueue(
            MockResponse().setBody("class Foo\n")
                .setHeader("Content-Type", "text/plain"),
        )

        val r = runBlocking {
            tool().run(
                JsonObject().apply {
                    addProperty("url", server.url("/o/r/main/dir/File.kt").toString())
                },
                ToolContext("t", 1, null),
            )
        }

        assertTrue(
            "the fallback must reach the file behind the redirect: ${r.error}",
            r.ok && r.output.contains("class Foo"),
        )
        val paths = server.takeRequest().path + server.takeRequest().path +
            server.takeRequest().path
        assertTrue(
            "the fallback route must have been tried: $paths",
            paths.contains("/o/r/raw/main/dir/File.kt"),
        )
    }

    @Test
    fun `a fallback that ends in a 404 is still an honest 404`() {
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(MockResponse().setResponseCode(404))

        val r = runBlocking {
            tool().run(
                JsonObject().apply {
                    addProperty("url", server.url("/o/r/main/dir/Missing.kt").toString())
                },
                ToolContext("t", 1, null),
            )
        }
        assertTrue("the failure must be reported: ${r.error}", !r.ok)
        assertTrue("the error must name the URL: ${r.error}", r.error!!.contains("404"))
    }
}
