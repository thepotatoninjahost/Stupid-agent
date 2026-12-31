package host.vorv.tools

import com.google.gson.JsonObject
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * WebFetchTool tests against a MockWebServer. The tool is given a PLAIN
 * OkHttpClient (no PublicDns) because MockWebServer binds to localhost —
 * which the production guard would correctly refuse. The SSRF tests for
 * the guard itself live in NetworkGuardTest.
 */
class WebFetchToolTest {

    private lateinit var server: MockWebServer
    private lateinit var tool: WebFetchTool

    @Before fun setUp() {
        server = MockWebServer()
        server.start()
        // Plain client + permissive host check: MockWebServer is loopback, which
        // the production guard rightly refuses. Redirect-hop policy is covered by
        // its own cases with a recording checkHost.
        tool = WebFetchTool(client = OkHttpClient(), checkHost = {})
    }

    @After fun tearDown() {
        server.shutdown()
    }

    private fun fetch(url: String): ToolResult = runBlocking {
        tool.run(JsonObject().apply { addProperty("url", url) }, ToolContext("t", 1, null))
    }

    @Test fun `fetches html and strips to text`() {
        server.enqueue(MockResponse().setBody(
            "<html><head><title>T</title></head><body><script>evil()</script><h1>Hello</h1><p>World</p></body></html>"
        ).setHeader("Content-Type", "text/html"))
        val r = fetch(server.url("/page").toString())
        assertTrue(r.ok)
        assertTrue(r.output.contains("Hello"))
        assertTrue(r.output.contains("World"))
        assertFalse("script body must be removed", r.output.contains("evil()"))
    }

    @Test fun `http error surfaces honestly`() {
        server.enqueue(MockResponse().setResponseCode(404))
        val r = fetch(server.url("/missing").toString())
        assertFalse(r.ok)
        assertTrue(r.error!!.contains("404"))
    }

    /**
     * 0.9.93: a bare "HTTP 404" cannot be told apart from a wrong path or a
     * wrong host, so the model blames the site instead of retrying. The failing
     * URL must be named.
     */
    @Test fun `http error names the failing url`() {
        server.enqueue(MockResponse().setResponseCode(404))
        val url = server.url("/missing").toString()
        val r = fetch(url)
        assertFalse(r.ok)
        assertTrue(
            "the error must name the URL that failed: ${r.error}",
            r.error!!.contains("/missing"),
        )
    }

    // -------------------------------------- 0.9.93: URL normalisation

    @Test fun `a trailing slash is removed from the path`() {
        assertEquals(
            "https://raw.githubusercontent.com/o/r/main/File.kt",
            tool.normaliseUrl("https://raw.githubusercontent.com/o/r/main/File.kt/"),
        )
    }

    @Test fun `several trailing slashes are removed`() {
        assertEquals(
            "https://example.com/a/b",
            tool.normaliseUrl("https://example.com/a/b///"),
        )
    }

    @Test fun `surrounding whitespace is trimmed`() {
        assertEquals(
            "https://example.com/a",
            tool.normaliseUrl("  https://example.com/a  "),
        )
    }

    @Test fun `an origin-only url keeps its slash`() {
        assertEquals("https://example.com/", tool.normaliseUrl("https://example.com/"))
    }

    @Test fun `a url with no path is untouched`() {
        assertEquals("https://example.com", tool.normaliseUrl("https://example.com"))
    }

    @Test fun `the query string is preserved`() {
        assertEquals(
            "https://example.com/a?x=1&y=2",
            tool.normaliseUrl("https://example.com/a/?x=1&y=2"),
        )
    }

    @Test fun `the fragment is preserved`() {
        assertEquals(
            "https://example.com/a#frag",
            tool.normaliseUrl("https://example.com/a/#frag"),
        )
    }

    /**
     * 0.9.93: the normalisation must actually reach the request, not just be a
     * helper. A trailing slash on a raw GitHub path is a reliable 404.
     */
    @Test fun `the request is made with the normalised url`() {
        server.enqueue(MockResponse().setBody("<html><body>ok</body></html>")
            .setHeader("Content-Type", "text/html"))
        val r = fetch(server.url("/page/").toString())
        assertTrue(r.ok)
        assertEquals("/page", server.takeRequest().path)
    }

    // ---------------------------------- 0.9.93: GitHub raw fallback

    @Test fun `a raw github url has a github-com fallback`() {
        assertEquals(
            "https://github.com/o/r/raw/main/dir/File.kt",
            tool.githubRawFallback("https://raw.githubusercontent.com/o/r/main/dir/File.kt"),
        )
    }

    @Test fun `a non-github url has no fallback`() {
        assertEquals(null, tool.githubRawFallback("https://example.com/a/b"))
    }

    @Test fun `a raw github url without a path has no fallback`() {
        assertEquals(null, tool.githubRawFallback("https://raw.githubusercontent.com/o"))
    }

    @Test fun `binary content type is refused`() {
        server.enqueue(MockResponse().setBody("PK\u0003\u0004binary")
            .setHeader("Content-Type", "application/octet-stream"))
        val r = fetch(server.url("/file.zip").toString())
        assertFalse(r.ok)
        assertTrue(r.error!!.contains("octet-stream"))
    }

    @Test fun `json content type is allowed`() {
        server.enqueue(MockResponse().setBody("""{"a":1}""").setHeader("Content-Type", "application/json"))
        val r = fetch(server.url("/data.json").toString())
        assertTrue(r.ok)
        assertTrue(r.output.contains("\"a\""))
    }

    @Test fun `non-http scheme is refused`() {
        val r = fetch("file:///data/data/host.vorv/databases/vorv.db")
        assertFalse(r.ok)
        assertTrue(r.error!!.contains("scheme"))
    }

    @Test fun `huge declared content length is refused before download`() {
        // A REAL oversized body (not a spoofed header): the server sends a
        // truthful 3 MB Content-Length, and the tool must refuse on the
        // precheck before buffering anything.
        val big = "a".repeat(3_000_000)
        server.enqueue(MockResponse().setBody(big).setHeader("Content-Type", "text/html"))
        val r = fetch(server.url("/huge").toString())
        assertFalse(r.ok)
        assertTrue(r.error!!.contains("too large", ignoreCase = true))
    }

    @Test fun `output is capped at 8000 chars with an honest marker`() {
        val big = "a".repeat(100_000)
        server.enqueue(MockResponse().setBody("<html><body>$big</body></html>")
            .setHeader("Content-Type", "text/html"))
        val r = fetch(server.url("/big").toString())
        assertTrue(r.ok)
        // M-2 (code review, 2026-11): the cap bounds the CONTENT at 8 000
        // chars; the marker announcing the cut follows it.
        assertTrue("content past the cap is dropped (got ${r.output.length})",
            r.output.length <= 8_200)
        assertTrue("the cut must be announced, not silent",
            r.output.contains("truncated at 8000 chars"))
    }

    @Test fun `citation is the fetched url`() {
        server.enqueue(MockResponse().setBody("<html><body>ok</body></html>").setHeader("Content-Type", "text/html"))
        val url = server.url("/cite").toString()
        val r = fetch(url)
        assertEquals("web", r.citation?.type)
        assertEquals(url, r.citation?.ref)
    }

    // ------------------------------------------- #158: every redirect hop checked

    @Test fun `a redirect is followed and the final url is cited`() {
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/final"))
        server.enqueue(
            MockResponse().setBody("<html><body>final page</body></html>")
                .setHeader("Content-Type", "text/html"),
        )
        val r = fetch(server.url("/start").toString())
        assertTrue(r.ok)
        assertTrue(r.output.contains("final page"))
        assertEquals(server.url("/final").toString(), r.citation?.ref)
    }

    @Test fun `a redirect to a host the policy refuses is never requested`() {
        val seen = mutableListOf<String>()
        val guarded = WebFetchTool(
            client = OkHttpClient(),
            checkHost = { host ->
                seen += host
                if (host == "169.254.169.254") {
                    throw java.net.UnknownHostException("metadata address blocked")
                }
            },
        )
        server.enqueue(
            MockResponse().setResponseCode(302)
                .setHeader("Location", "http://169.254.169.254/latest/meta-data/"),
        )
        val r = runBlocking {
            guarded.run(
                JsonObject().apply { addProperty("url", server.url("/start").toString()) },
                ToolContext("t", 1, null),
            )
        }
        assertFalse(r.ok)
        assertTrue(
            "the refusal must name the guard",
            r.error!!.contains("metadata address blocked"),
        )
        assertEquals(
            "the blocked hop is checked before any call to it",
            "169.254.169.254",
            seen.last(),
        )
    }

    @Test fun `a redirect chain longer than the cap is refused`() {
        repeat(6) { i ->
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/r${i + 1}"))
        }
        val r = fetch(server.url("/r0").toString())
        assertFalse(r.ok)
        assertTrue(r.error!!.contains("more than 5 redirects"))
    }

    // ---------------------------------------------- M4: byte-true cap

    @Test fun `byte budget caps bytes, not chars — multi-byte content`() {
        // M4: the old loop counted decoded CHARS against maxBytes, so 3-byte
        // CJK text pulled up to 3x the nominal byte cap through. readCappedUtf8
        // counts actual bytes and its marker names BYTES.
        val cjk = "語".repeat(1_000_000)          // 3 MB of UTF-8 bytes
        val out = readCappedUtf8(
            java.io.ByteArrayInputStream(cjk.toByteArray(Charsets.UTF_8)), 2_000_000L)
        assertTrue(
            "truncation marker must name bytes",
            out.contains("truncated at 2000000 bytes"),
        )
        // 2,000,000 bytes ÷ 3 bytes/char ≈ 666,666 chars + marker line.
        assertTrue("decoded body stays under the byte cap", out.length < 700_000)
        // The cap must have cut in the MIDDLE of the byte stream: the last
        // decoded char boundary is clean (no U+FFFD from a split sequence).
        assertFalse("no replacement chars from a split multi-byte tail", out.contains("\uFFFD"))
    }

    @Test fun `readCappedUtf8 reads small streams whole`() {
        val out = readCappedUtf8(
            java.io.ByteArrayInputStream("hello".toByteArray(Charsets.UTF_8)), 100L)
        assertEquals("hello", out)
    }

    @Test fun `trimPartialUtf8Tail drops a split multi-byte character`() {
        val text = "日本語"                       // three 3-byte chars
        val whole = text.toByteArray(Charsets.UTF_8)
        // Cut one byte into the last character's 3-byte sequence.
        val split = whole.copyOf(whole.size - 1)

        val trimmed = trimPartialUtf8Tail(split)
        assertEquals("the partial last char is cut, not replaced", "日本", trimmed.toString(Charsets.UTF_8))
    }

    @Test fun `trimPartialUtf8Tail keeps complete sequences`() {
        val text = "abc日本語"
        assertEquals(text, trimPartialUtf8Tail(text.toByteArray(Charsets.UTF_8)).toString(Charsets.UTF_8))
    }

    /**
     * A-210: only 3-byte characters were cut. The 2-byte and 4-byte arms of
     * trimPartialUtf8Tail are separate branches and had no case.
     */
    @Test fun `trimPartialUtf8Tail drops a split two-byte character`() {
        val whole = "caf\u00e9".toByteArray(Charsets.UTF_8)
        val cut = trimPartialUtf8Tail(whole.copyOf(whole.size - 1))
        assertEquals("caf", cut.toString(Charsets.UTF_8))
    }

    @Test fun `trimPartialUtf8Tail drops a split four-byte character at every cut`() {
        val whole = "a\uD83D\uDE42".toByteArray(Charsets.UTF_8)
        for (drop in 1..3) {
            val cut = trimPartialUtf8Tail(whole.copyOf(whole.size - drop))
            assertEquals(
                "a $drop-byte cut must leave only the complete character",
                "a",
                cut.toString(Charsets.UTF_8),
            )
            assertFalse(cut.toString(Charsets.UTF_8).contains("\uFFFD"))
        }
    }

    @Test fun `trimPartialUtf8Tail handles ascii-only and empty`() {
        assertEquals("abc", trimPartialUtf8Tail("abc".toByteArray(Charsets.UTF_8)).toString(Charsets.UTF_8))
        assertTrue(trimPartialUtf8Tail(ByteArray(0)).isEmpty())
    }
}
