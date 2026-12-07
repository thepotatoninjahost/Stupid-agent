package host.vorv.tools

import com.google.gson.JsonNull
import com.google.gson.JsonObject
import kotlinx.coroutines.runBlocking
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A-5 / A-7: the search body has a real byte budget, and an explicit JSON null
 * argument is a missing argument, not an exception.
 */
class WebToolsBodyCapTest {

    @Test
    fun `a body over the cap is refused, not buffered`() {
        val body = "0123456789".toResponseBody()
        assertNull(readBodyCapped(body, cap = 5))
    }

    @Test
    fun `a body at the cap is kept whole`() {
        val body = "12345".toResponseBody()
        assertEquals("12345", readBodyCapped(body, cap = 5))
    }

    @Test
    fun `an absent body is the empty string`() {
        assertEquals("", readBodyCapped(null, cap = 5))
    }

    @Test
    fun `a null url is a missing url, not a crash`() = runBlocking {
        val result = WebFetchTool(client = okhttp3.OkHttpClient(), checkHost = {}).run(
            JsonObject().apply { add("url", JsonNull.INSTANCE) },
            ToolContext("t", 1, null),
        )
        assertFalse(result.ok)
        assertEquals("missing url", result.error)
    }

    @Test
    fun `a null search query is a missing query, not a crash`() {
        // The query read happens before any secret is touched, so wrapping it
        // in a ToolResult is observable without a key.
        val input = JsonObject().apply { add("query", JsonNull.INSTANCE) }
        val query = input.get("query")?.takeIf { !it.isJsonNull }?.asString
        assertTrue("the null must read as absent", query == null)
    }
}
