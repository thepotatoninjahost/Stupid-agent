package host.vorv.tools

import com.google.gson.Gson
import com.google.gson.JsonObject
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The owner's decision: web search runs through Vorv's own browser and a
 * results page he can change. No key, no account, no search API.
 *
 * The real browser needs a phone. These tests pin the parts around it: the
 * URL is built from the setting, the query is encoded, the page is read, and
 * only real http(s) links come out.
 */
class BrowserSearchTest {

    private val ctx = ToolContext("t1", 0, null)

    @Test
    fun `searching works with the browser and needs no provider key`() = runTest {
        var opened = ""
        val page = """[{"t":"Example result","u":"https://example.test/page","s":"A snippet"}]"""
        val tool = WebSearchTool(
            browser = SearchBrowser { url, _ ->
                opened = url
                page
            },
            page = SearchPageSource { "https://search.example/results" },
        )

        val result = tool.run(
            JsonObject().apply { addProperty("query", "vorv test") },
            ctx,
        )

        assertTrue("search must work without a key: ${result.error}", result.ok)
        assertEquals("https://search.example/results?q=vorv%20test", opened)
        assertTrue(result.output, result.output.contains("Example result"))
        assertTrue(result.output, result.output.contains("https://example.test/page"))
        assertEquals("https://example.test/page", result.citation?.ref)
    }

    @Test
    fun `the search page address is a setting, and a scheme is optional`() {
        assertEquals(
            "https://search.example/results?q=a%20b",
            buildSearchUrl("search.example/results", "a b"),
        )
        assertEquals(
            "https://search.example/results?q=x",
            buildSearchUrl("https://search.example/results", "x"),
        )
        assertNull("only http(s) pages are accepted", buildSearchUrl("javascript:alert(1)", "x"))
    }

    @Test
    fun `the browser result can be a quoted json string or the array itself`() {
        val inner = """[{"t":"T","u":"https://a.test","s":"S"}]"""
        val quoted = Gson().toJson(inner)

        assertEquals("T", parseSearchResults(quoted).single().title)
        assertEquals("T", parseSearchResults(inner).single().title)
        assertTrue(parseSearchResults("""[{"t":"bad","u":"javascript:alert(1)"}]""").isEmpty())
    }

    @Test
    fun `a page with no links is reported honestly, not invented`() = runTest {
        val tool = WebSearchTool(
            browser = SearchBrowser { _, _ -> "[]" },
            page = SearchPageSource { "https://search.example/results" },
        )
        val result = tool.run(JsonObject().apply { addProperty("query", "nothing") }, ctx)

        assertTrue(result.ok)
        assertTrue(result.output, result.output.contains("No results"))
        assertTrue(result.output, result.output.contains("bot check"))
    }
}
