package host.vorv.healer

import host.vorv.llm.provider.ProviderChainLlm
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Self-repair must obey the owner's rule — "the very best model for coding
 * each and every time" — exactly like the chat send path. `cloudRoutes` builds
 * the pool with `ProviderChainLlm.routes` (each door on its own default) and
 * then calls [RepairModelResolver.rankRoutes]. These cases pin that step: a
 * repair on a key must be sent to the same best free coder a chat turn would
 * use, not to a door's weaker default.
 */
class RepairModelResolverTest {

    private fun route(
        providerId: String,
        modelId: String,
        alternates: List<String> = emptyList(),
    ) = ProviderChainLlm.Route(
        providerId = providerId,
        label = "$providerId · $modelId",
        baseUrl = "https://example.invalid/v1",
        apiKey = "k",
        modelId = modelId,
        alternateModels = alternates,
    )

    @Test
    fun `a repair upgrades OpenRouter's generic free alias to the 550B free coder`() {
        // Exactly what ProviderPool.routes hands over for OpenRouter: the door's
        // default is the `openrouter/free` alias (unranked), and the better free
        // ids it actually serves are carried as alternates.
        val openrouter = route(
            providerId = "openrouter",
            modelId = "openrouter/free",
            alternates = listOf(
                "nvidia/nemotron-3-ultra-550b-a55b:free",
                "google/gemma-4-31b-it:free",
            ),
        )

        val ranked = RepairModelResolver.rankRoutes("openrouter", listOf(openrouter))

        assertEquals(
            "a repair must use the strongest free coder the key can reach",
            "nvidia/nemotron-3-ultra-550b-a55b:free",
            ranked.single().modelId,
        )
    }

    @Test
    fun `doors are tried best model first, not in pool order`() {
        // Gemini (gemini-3.8, ranked below Qwen) is listed before Groq, but the
        // stronger Qwen coder must be tried first.
        val gemini = route("gemini", "gemini-3.8-flash")
        val groq = route("groq", "qwen/qwen3.8-27b")

        val ranked = RepairModelResolver.rankRoutes("gemini", listOf(gemini, groq))

        assertEquals("qwen/qwen3.8-27b", ranked.first().modelId)
    }

    @Test
    fun `the owner's own custom address is left exactly as he set it`() {
        val custom = route("custom", "my-lan-coder")

        val ranked = RepairModelResolver.rankRoutes("custom", listOf(custom))

        assertEquals(listOf(custom), ranked)
    }
}
