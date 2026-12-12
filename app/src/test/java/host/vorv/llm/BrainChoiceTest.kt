package host.vorv.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 0.9.13 — the header said "Cloud — needs API key" while a downloaded on-phone
 * coder sat unused. These pin the four answers so the label and the engine can
 * never disagree again.
 */
class BrainChoiceTest {

    @Test
    fun `a chosen local mode is never quietly replaced by the cloud`() {
        assertEquals("local", BrainChoice.mode("local", hasApiKey = true, localModelReady = false))
        assertFalse(BrainChoice.usable("local", hasApiKey = true, localModelReady = false))
    }

    // A-163: no case asserted that a downloaded local brain is usable, so
    // usable() could have returned false for every "local" input while the
    // boot gate silently refused every send.
    @Test
    fun `a downloaded local coder is usable in local mode`() {
        assertTrue(BrainChoice.usable("local", hasApiKey = false, localModelReady = true))
        assertTrue(BrainChoice.usable("local", hasApiKey = true, localModelReady = true))
    }

    @Test
    fun `no key but a downloaded coder runs on the coder`() {
        assertEquals("local", BrainChoice.mode("cloud", hasApiKey = false, localModelReady = true))
        assertTrue(BrainChoice.usable("cloud", hasApiKey = false, localModelReady = true))
        assertEquals(
            "no cloud key — running on the on-phone coder",
            BrainChoice.notice("cloud", hasApiKey = false, localModelReady = true),
        )
    }

    @Test
    fun `a key keeps the cloud in charge`() {
        assertEquals("cloud", BrainChoice.mode("cloud", hasApiKey = true, localModelReady = true))
        assertTrue(BrainChoice.usable("cloud", hasApiKey = true, localModelReady = true))
        assertNull(BrainChoice.notice("cloud", hasApiKey = true, localModelReady = true))
    }

    /**
     * #110: 402 (no credit) was not a hard failure, so the header called the
     * brain usable while every send was guaranteed to fail with "no credit".
     */
    @Test
    fun `no credit is a hard failure, not a usable cloud`() {
        val facts = BrainFacts(
            llmMode = "cloud",
            providerId = "openrouter",
            providerLabel = "OpenRouter",
            baseUrl = "https://openrouter.ai/api/v1",
            modelId = "openrouter/free",
            keyPresent = true,
            localDownloaded = false,
            lastExchange = BrainFacts.Exchange(
                url = "https://openrouter.ai/api/v1/chat/completions",
                model = "openrouter/free",
                authorizationSent = true,
                code = 402,
                body = """{"error":"insufficient balance"}""",
            ),
        )

        val r = BrainChoice.resolve(facts)

        assertFalse("a guaranteed-failing send must not be called usable", r.usable)
        assertTrue(r.notice!!, r.notice.contains("402"))
        assertTrue(r.notice, r.notice.contains("no credit"))
    }

    @Test
    fun `nothing downloaded and no key means no brain, said plainly`() {
        assertEquals("cloud", BrainChoice.mode("cloud", hasApiKey = false, localModelReady = false))
        assertFalse(BrainChoice.usable("cloud", hasApiKey = false, localModelReady = false))
        assertNull(BrainChoice.notice("cloud", hasApiKey = false, localModelReady = false))
    }
}
