package host.vorv.tools

import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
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
}
