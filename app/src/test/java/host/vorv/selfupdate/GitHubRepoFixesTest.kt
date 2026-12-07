package host.vorv.selfupdate

import android.app.Application
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/**
 * #191: the build query must name the APK workflow, or any other workflow on
 * main is reported as "the build".
 *
 * #192: a 403 is explained from GitHub's own body — rate limit, SSO, or a
 * genuinely missing permission — so the owner is sent to the right fix.
 *
 * #193: the download limit must hold without a Content-Length header.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class GitHubRepoFixesTest {

    private val repo = GitHubRepo(null, OkHttpClient())

    @Test
    fun `the newest run is read from the build workflow only`() {
        val url = repo.latestRunUrl()
        assertTrue(
            "the URL must scope the runs to build.yml: $url",
            url.contains("/actions/workflows/${GitHubRepo.WORKFLOW_FILE}/runs"),
        )
        assertTrue("and still to main", url.contains("branch=main"))
    }

    @Test
    fun `a rate-limited 403 says it is a rate limit`() {
        val text = repo.explain(403, """{"message":"API rate limit exceeded for 1.2.3.4"}""")
        assertTrue("the owner must not be told to edit the token: $text", text.contains("rate-limit"))
    }

    @Test
    fun `an SSO-blocked 403 says SSO, not Contents`() {
        val text = repo.explain(403, "Resource not accessible: SAML SSO enforcement")
        assertTrue("the SSO cause must be named: $text", text.contains("SSO"))
    }

    @Test
    fun `a plain 403 still points at Contents`() {
        val text = repo.explain(403, "Resource not accessible by personal access token")
        assertTrue("a real permission failure keeps its fix: $text", text.contains("Contents"))
    }

    @Test
    fun `a download that passes the limit is refused`() {
        val out = ByteArrayOutputStream()
        val error = runCatching {
            copyBounded(ByteArrayInputStream(ByteArray(11)), out, limit = 10)
        }.exceptionOrNull()
        assertTrue("the copy must fail: ${error?.message}", error is GitHubRepo.GitHubError)
        assertEquals("nothing past the limit may be written", 0, out.size())
    }

    // A-69: an empty file is base64 with an empty content string, not a
    // folder or an oversized file.
    @Test
    fun `an empty file reads as an empty string`() {
        val server = okhttp3.mockwebserver.MockWebServer()
        try {
            server.enqueue(
                okhttp3.mockwebserver.MockResponse()
                    .setBody("""{"encoding":"base64","content":""}"""),
            )
            val local = GitHubRepo(
                token = null,
                client = OkHttpClient(),
                apiBase = server.url("/").toString().trimEnd('/'),
            )
            assertEquals("", local.getFile("docs/empty.txt"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `content that is not base64 is still refused`() {
        val server = okhttp3.mockwebserver.MockWebServer()
        try {
            server.enqueue(
                okhttp3.mockwebserver.MockResponse()
                    .setBody("""{"encoding":"none"}"""),
            )
            val local = GitHubRepo(
                token = null,
                client = OkHttpClient(),
                apiBase = server.url("/").toString().trimEnd('/'),
            )
            val error = runCatching { local.getFile("docs/folder") }.exceptionOrNull()
            assertTrue("must be a GitHub sentence: $error", error is GitHubRepo.GitHubError)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `a download exactly at the limit is kept whole`() {
        val out = ByteArrayOutputStream()
        val copied = copyBounded(ByteArrayInputStream(ByteArray(10)), out, limit = 10)
        assertEquals(10L, copied)
        assertEquals(10, out.size())
    }
}
