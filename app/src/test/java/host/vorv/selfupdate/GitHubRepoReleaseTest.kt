package host.vorv.selfupdate

import android.app.Application
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The commit of a build, read the way the phone reads it.
 *
 * A release that names no commit was the second half of the broken self-update
 * road: `Release.commitSha()` returned null, `SelfUpdate.buildMatches` was
 * false for every commit, and the phone refused to install a build it could
 * not name — while GitHub was holding the answer in the release's tag.
 *
 * These tests use a local server instead of GitHub, so the real request paths
 * (`/releases/tags/{tag}` and `/git/ref/tags/{tag}`) are exercised, not just
 * the parsing of a hand-made object.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class GitHubRepoReleaseTest {

    private fun server(): MockWebServer = MockWebServer().apply { start() }

    private fun repo(server: MockWebServer) = GitHubRepo(
        token = null,
        client = OkHttpClient(),
        apiBase = server.url("/").toString().trimEnd('/'),
    )

    private fun releaseJson(notes: String, assets: String = "[]") = """
        {
          "tag_name": "ci-latest",
          "name": "Vorv - latest build",
          "body": ${org.json.JSONObject.quote(notes)},
          "assets": $assets
        }
    """.trimIndent()

    @Test
    fun `a release whose notes name no commit takes the commit from its tag`() {
        val server = server()
        try {
            server.enqueue(
                MockResponse().setBody(
                    releaseJson(
                        notes = "Vorv 0.9.89-beta (code 136).",
                        assets = """
                            [{"name":"app-debug.apk","url":"https://example/app-debug.apk",
                              "size":281619231,"state":"uploaded"}]
                        """.trimIndent(),
                    ),
                ),
            )
            server.enqueue(
                MockResponse().setBody(
                    """
                    {"ref":"refs/tags/ci-latest",
                     "object":{"sha":"d8f07b11ee89e0712c9626eb19230c1c4dd03a6e",
                               "type":"commit"}}
                    """.trimIndent(),
                ),
            )
            val release = repo(server).release()
            assertEquals("d8f07b11ee89e0712c9626eb19230c1c4dd03a6e", release?.commitSha())
            assertTrue(
                "the release's APK must still be selectable",
                SelfUpdate.apkAsset(release!!) != null,
            )
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `a release that names its commit is not asked for the tag`() {
        val server = server()
        try {
            server.enqueue(
                MockResponse().setBody(
                    releaseJson(
                        notes = "Automated CI output of commit 1a2b3c4d5e6f7a8b9c0d1e2f3a4b5c6d7e8f9a0b.",
                    ),
                ),
            )
            val release = repo(server).release()
            assertEquals("1a2b3c4d5e6f7a8b9c0d1e2f3a4b5c6d7e8f9a0b", release?.commitSha())
            assertEquals(
                "the tag must not be read when the release names its commit",
                1,
                server.requestCount,
            )
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `a tag GitHub will not describe leaves the release readable`() {
        val server = server()
        try {
            server.enqueue(MockResponse().setBody(releaseJson(notes = "Vorv 0.9.89-beta.")))
            server.enqueue(MockResponse().setResponseCode(404).setBody("""{"message":"Not Found"}"""))
            val release = repo(server).release()
            assertTrue("the release itself must still be read", release != null)
            assertEquals(null, release?.commitSha())
        } finally {
            server.shutdown()
        }
    }

    /**
     * `release()` must ask the server it was given, not the hardcoded GitHub.
     *
     * WHY THIS TEST EXISTS: the pre-fix `release()` used the constant
     * `https://api.github.com` and ignored the `apiBase` seam, so a test that
     * pointed the class at a local server silently read the LIVE GitHub API
     * instead. The other two tests in this class still passed against that
     * pre-fix code — for the wrong reason — so nothing failed loudly. A test
     * that only asserted on the returned values could not tell a real pass
     * from a pass caused by talking to production. This one asserts that the
     * request actually arrived at the server the test set up.
     */
    @Test
    fun `the release is read from the server the class was given`() {
        val server = server()
        try {
            server.enqueue(MockResponse().setBody(releaseJson(notes = "Vorv 0.9.89-beta.")))
            server.enqueue(MockResponse().setResponseCode(404).setBody("""{"message":"Not Found"}"""))
            repo(server).release()
            assertTrue(
                "the release must be read from this server, not from api.github.com",
                server.requestCount >= 1,
            )
            val path = server.takeRequest().path.orEmpty()
            assertTrue(
                "the request must be the release-by-tag path, but it was '$path'",
                path.contains("/releases/tags/ci-latest"),
            )
        } finally {
            server.shutdown()
        }
    }
}
