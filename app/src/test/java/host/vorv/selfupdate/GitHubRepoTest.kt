package host.vorv.selfupdate

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A-71: a source path is one URL path parameter, never URL syntax.
 *
 * `isSelfSourcePath` deliberately accepts spaces and `#`, `?`, `%` in a file
 * name. Concatenating that path into the contents URL made `#` start a
 * fragment and `?` start the query, so the PUT could target a different file
 * from the one the owner approved. These tests parse the built URL the way
 * OkHttp will, so an unencoded delimiter cannot hide.
 */
class GitHubRepoTest {

    private val repo = GitHubRepo(token = null)

    @Test
    fun `a hash is encoded instead of starting a fragment`() {
        val url = repo.contentsUrl(
            "app/src/main/java/host/vorv/AgentViewModel.kt#x.kt",
        ).toHttpUrl()

        assertEquals(
            "/repos/thepotatoninjahost/Stupid-agent/contents/" +
                "app/src/main/java/host/vorv/AgentViewModel.kt%23x.kt",
            url.encodedPath,
        )
        assertNull("a # in the name must not become a fragment", url.fragment)
        assertEquals("ref=main", url.query)
    }

    @Test
    fun `a question mark stays in the file name`() {
        val url = repo.contentsUrl("app/src/main/java/host/vorv/What?.kt").toHttpUrl()

        assertTrue(url.encodedPath, url.encodedPath.endsWith("/What%3F.kt"))
        assertEquals("the path must not start a query", "ref=main", url.query)
    }

    @Test
    fun `a percent is escaped rather than left to be decoded`() {
        val url = repo.contentsUrl("app/src/main/java/host/vorv/A%2Fb.kt").toHttpUrl()

        assertTrue(url.encodedPath, url.encodedPath.endsWith("/A%252Fb.kt"))
    }

    @Test
    fun `a space is escaped as a path character`() {
        val url = repo.contentsUrl("app/src/main/java/host/vorv/My File.kt").toHttpUrl()

        assertTrue(url.encodedPath, url.encodedPath.endsWith("/My%20File.kt"))
        assertTrue("a path space is %20, not form-encoded +", !url.encodedPath.contains("+"))
    }

    @Test
    fun `an ordinary source path is unchanged`() {
        val url = repo.contentsUrl("app/src/main/java/host/vorv/MainActivity.kt").toHttpUrl()

        assertEquals(
            "/repos/thepotatoninjahost/Stupid-agent/contents/app/src/main/java/host/vorv/MainActivity.kt",
            url.encodedPath,
        )
        assertEquals("main", url.queryParameter("ref"))
    }
}
