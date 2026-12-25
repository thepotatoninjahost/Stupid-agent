package host.vorv.tools

import com.google.gson.JsonObject
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit finding 15 (0.9.52): web_search must not silently clamp the requested
 * number of results.
 */
class WebSearchNumTest {

    private val ctx = ToolContext("t1", 0, null)

    private fun hits(count: Int): String = (1..count).joinToString(",", "[", "]") { i ->
        """{"t":"Result $i","u":"https://example.test/$i","s":"Snippet $i"}"""
    }

    private fun toolReturning(raw: String) = WebSearchTool(
        browser = SearchBrowser { _, _ -> raw },
        page = SearchPageSource { "https://search.example/results" },
    )

    @Test
    fun `asking for 15 results returns 15, not 10`() = runTest {
        val result = toolReturning(hits(25)).run(
            JsonObject().apply {
                addProperty("query", "vorv")
                addProperty("num", 15)
            },
            ctx,
        )
        assertTrue("search must succeed: ${result.error}", result.ok)
        val urls = result.output.lines().count { it.trim().startsWith("URL: https://example.test/") }
        assertEquals("the tool must honour num=15 (schema says 1-20)", 15, urls)
    }

    @Test
    fun `asking for more than 20 says plainly that 20 were returned`() = runTest {
        val result = toolReturning(hits(25)).run(
            JsonObject().apply {
                addProperty("query", "vorv")
                addProperty("num", 50)
            },
            ctx,
        )
        assertTrue("search must succeed: ${result.error}", result.ok)
        val urls = result.output.lines().count { it.trim().startsWith("URL: https://example.test/") }
        assertEquals("the tool must honour the schema maximum of 20", 20, urls)
        assertTrue(
            "the tool must say it capped the request, not hide it: ${result.output}",
            result.output.contains("50") && result.output.contains("20"),
        )
    }
}
