package host.vorv.tools

import com.google.gson.JsonObject
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit finding 12 (0.9.52): web_search must not present a malformed scraper
 * reply as "No results".
 */
class WebSearchMalformedTest {

    private val ctx = ToolContext("t1", 0, null)

    private fun toolReturning(raw: String) = WebSearchTool(
        browser = SearchBrowser { _, _ -> raw },
        page = SearchPageSource { "https://search.example/results" },
    )

    @Test
    fun `malformed scraper json is a failure with the reason, not no results`() = runTest {
        val result = toolReturning("{not json at all").run(
            JsonObject().apply { addProperty("query", "vorv") },
            ctx,
        )
        assertFalse("malformed JSON must not report success", result.ok)
        assertTrue("must not claim the web had no results: ${result.output}", !result.output.contains("No results"))
        assertTrue("the error must say the search failed: ${result.error}", result.error.orEmpty().contains("web_search failed"))
        assertTrue(
            "the error must say why: ${result.error}",
            result.error.orEmpty().contains("unreadable", ignoreCase = true) ||
                result.error.orEmpty().contains("JSON", ignoreCase = true) ||
                result.error.orEmpty().contains("parse", ignoreCase = true),
        )
    }

    @Test
    fun `blank scraper reply is a failure, not no results`() = runTest {
        val result = toolReturning("   ").run(
            JsonObject().apply { addProperty("query", "vorv") },
            ctx,
        )
        assertFalse("an empty reply from the browser is not a real empty result set", result.ok)
        assertTrue(result.error.orEmpty().contains("web_search failed"))
        assertTrue(
            "must explain why: ${result.error}",
            result.error.orEmpty().contains("empty", ignoreCase = true) ||
                result.error.orEmpty().contains("no answer", ignoreCase = true),
        )
    }

    @Test
    fun `a valid empty list still reports no results`() = runTest {
        val result = toolReturning("[]").run(
            JsonObject().apply { addProperty("query", "vorv") },
            ctx,
        )
        assertTrue(result.ok)
        assertTrue(result.output, result.output.contains("No results"))
    }
}
