package host.vorv.llm.provider

import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BrainHttpTest {

    private fun headers(provider: Provider?, key: String): Map<String, String> =
        BrainHttp.applyAuth(Request.Builder().url("https://example.com/v1/chat/completions"), provider, key)
            .build()
            .headers
            .toMap()

    @Test
    fun `a key goes in the bearer header by default`() {
        assertEquals("Bearer abc", headers(null, "abc")["Authorization"])
    }

    @Test
    fun `a provider that wants x-api-key gets it without a prefix`() {
        // Built here, not looked up: the shipped list holds no x-api-key preset.
        val xApiKey = Provider(
            id = "somewhere",
            label = "somewhere",
            baseUrl = "https://example.test/v1",
            authStyle = Provider.AuthStyle.X_API_KEY,
        )
        assertEquals("abc", headers(xApiKey, "abc")["x-api-key"])
        assertNull(headers(xApiKey, "abc")["Authorization"])
    }

    // A-179: API_KEY and NONE were never exercised, so an added header in
    // either branch would go unnoticed.
    @Test
    fun `api-key style uses the api-key header`() {
        val p = Provider.custom("https://x").copy(authStyle = Provider.AuthStyle.API_KEY)
        assertEquals("abc", headers(p, "abc")["api-key"])
        assertNull(headers(p, "abc")["Authorization"])
        assertNull(headers(p, "abc")["x-api-key"])
    }

    @Test
    fun `none style sends no credential at all`() {
        val p = Provider.custom("https://x").copy(authStyle = Provider.AuthStyle.NONE)
        assertTrue("no auth header for NONE: ${headers(p, "abc")}", headers(p, "abc").isEmpty())
    }

    @Test
    fun `the header label names the provider and the model`() {
        assertEquals("somewhere · m", BrainHttp.labelFor(Provider.custom("https://x").copy(label = "somewhere"), "m"))
        assertEquals("m", BrainHttp.labelFor(null, "m"))
        assertEquals("m", BrainHttp.labelFor(Provider.custom("https://x").copy(label = "  "), "m"))
    }

    @Test
    fun `a blank key adds no header at all`() {
        assertTrue(headers(null, "   ").isEmpty())
        assertTrue(headers(Provider.custom("https://x"), "").isEmpty())
    }

    @Test
    fun `a refused key is explained as a key problem`() {
        val s = BrainHttp.explain(401, "{\"error\":\"Missing Authentication header\"}", "OpenRouter", "x/y")
        assertTrue(s, s.contains("rejected the key"))
        assertTrue(s, s.contains("OpenRouter"))
    }

    @Test
    fun `a retired model points at Refresh list`() {
        assertTrue(BrainHttp.explain(404, "not found", "OpenRouter", "no-such-model").contains("Refresh list"))
        assertTrue(BrainHttp.explain(400, "{\"message\":\"model not found\"}", "OpenRouter", "no-such-model").contains("Refresh list"))
    }

    @Test
    fun `busy and broke and outage are told apart`() {
        assertTrue(BrainHttp.explain(429, "", "Groq", "m").contains("not your key"))
        assertTrue(BrainHttp.explain(402, "", "OpenAI", "m").contains("no credit"))
        assertTrue(BrainHttp.explain(503, "", "Cerebras", "m").contains("outage"))
        assertTrue(BrainHttp.explain(null, "", "DeepSeek", "m").contains("could not be reached"))
    }

    @Test
    fun `an empty success is called what it is`() {
        val s = BrainHttp.explain(200, "{\"choices\":[]}", "OpenAI", "gone")
        assertTrue(s, s.contains("probably retired"))
    }
}
