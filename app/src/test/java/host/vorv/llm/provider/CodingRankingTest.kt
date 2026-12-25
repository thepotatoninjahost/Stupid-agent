package host.vorv.llm.provider

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The owner's rule, pinned: the best coding model first, the next-best after
 * it, and an unknown alias never preferred over a model we know.
 */
class CodingRankingTest {

    // The order is process-wide, so every test starts and ends on the default
    // and cannot leak a custom order into the pool tests.
    @Before
    fun resetBefore() = CodingRanking.setOrder(null)

    @After
    fun resetAfter() = CodingRanking.setOrder(null)

    @Test
    fun `the ultra coder ranks above everything else`() {
        assertEquals(0, CodingRanking.rankOf("nvidia/nemotron-3-ultra-550b-a55b"))
        // A ":free" alias of the same family still matches the family.
        assertEquals(0, CodingRanking.rankOf("nvidia/nemotron-3-ultra-550b-a55b:free"))
    }

    @Test
    fun `the maintained order is shown to the owner best first`() {
        val order = CodingRanking.displayOrder()
        assertTrue("the owner must be able to see the list", order.isNotEmpty())
        assertTrue("the strongest coder is listed first", order.first().contains("Nemotron 3 Ultra 550B"))
        assertTrue("every line is a plain name", order.all { it.isNotBlank() })
    }

    @Test
    fun `the owner can move a family and it changes the leader`() {
        val before = CodingRanking.currentOrder().indexOf("gemini-3.8")
        CodingRanking.move("gemini-3.8", up = true)
        assertTrue(CodingRanking.currentOrder().indexOf("gemini-3.8") < before)
        // The ultra model is untouched until he moves something above it.
        assertEquals(0, CodingRanking.rankOf("nvidia/nemotron-3-ultra-550b-a55b"))

        // Step the small 8B to the top; it stops at the top, never wraps.
        repeat(CodingRanking.currentOrder().size) { CodingRanking.move("llama-3.1-8b", up = true) }
        assertEquals(0, CodingRanking.rankOf("@cf/meta/llama-3.1-8b-instruct"))
        assertEquals("Llama 3.1 8B", CodingRanking.displayOrder().first())
    }

    @Test
    fun `a move at the top or bottom is a no-op`() {
        val before = CodingRanking.currentOrder()
        assertEquals(before, CodingRanking.move("nemotron-3-ultra-550b", up = true))
        assertEquals(before, CodingRanking.move("llama-3.1-8b", up = false))
    }

    @Test
    fun `a saved order ignores unknown ids and keeps every known family`() {
        val normalized = CodingRanking.normalize(listOf("not-a-model", "gemini-3.8"))
        assertEquals("Gemini 3.8", CodingRanking.labelFor(normalized.first()))
        assertEquals(CodingRanking.matchKeys().size, normalized.size)
        assertTrue(normalized.none { it == "not-a-model" })
    }

    @Test
    fun `clearing the saved order restores the built-in order`() {
        CodingRanking.setOrder(listOf("llama-3.1-8b"))
        assertEquals(0, CodingRanking.rankOf("llama-3.1-8b"))
        CodingRanking.setOrder(null)
        assertEquals("NVIDIA Nemotron 3 Ultra 550B", CodingRanking.displayOrder().first())
    }

    @Test
    fun `deepseek and qwen coder lines rank above general small models`() {
        val deepseek = CodingRanking.rankOf("deepseek-ai/DeepSeek-V4.1-Flash:fastest")
        val qwenCoder = CodingRanking.rankOf("qwen/qwen3-coder-next")
        val small = CodingRanking.rankOf("@cf/meta/llama-3.1-8b-instruct")
        assertTrue("deepseek $deepseek must beat the 8B $small", deepseek < small)
        assertTrue("the coder $qwenCoder must beat the 8B $small", qwenCoder < small)
    }

    @Test
    fun `an unpredictable free alias is unknown, never assumed strong`() {
        assertEquals(CodingRanking.UNKNOWN_RANK, CodingRanking.rankOf("openrouter/free"))
        assertEquals(CodingRanking.UNKNOWN_RANK, CodingRanking.rankOf("kilo-auto/free"))
        assertEquals(CodingRanking.UNKNOWN_RANK, CodingRanking.rankOf(""))
    }

    @Test
    fun `bestOf picks the strongest and ignores blanks`() {
        assertEquals(
            "qwen/qwen3-coder-next",
            CodingRanking.bestOf(listOf("openrouter/free", "", "qwen/qwen3-coder-next")),
        )
        assertNull(CodingRanking.bestOf(listOf("", "  ")))
    }

    private fun route(provider: String, model: String, alternates: List<String> = emptyList()) =
        ProviderChainLlm.Route(
            providerId = provider,
            label = "$provider · $model",
            baseUrl = "https://$provider.test/v1",
            apiKey = "k",
            modelId = model,
            alternateModels = alternates,
        )

    @Test
    fun `prioritize sorts best model first and breaks ties by pool order`() {
        val out = CodingRanking.prioritize(
            listOf(
                route("cf", "@cf/meta/llama-3.1-8b-instruct"),
                route("nv", "nvidia/nemotron-3-ultra-550b-a55b"),
                route("groq", "qwen/qwen3.8-27b"),
            ),
        )
        assertEquals(
            listOf("nv", "groq", "cf"),
            out.map { it.providerId },
        )
    }

    @Test
    fun `bestRoute upgrades a door to the best model it can serve`() {
        val upgraded = CodingRanking.bestRoute(
            route("groq", "qwen/qwen3.8-27b", alternates = listOf("openrouter/free")),
        )
        assertEquals("qwen/qwen3.8-27b", upgraded.modelId)
        assertTrue(upgraded.label.endsWith("qwen/qwen3.8-27b"))
    }

    @Test
    fun `bestRoute keeps a better alternate as the primary`() {
        val upgraded = CodingRanking.bestRoute(
            route("nv", "nvidia/nemotron-3.5-bolt-e4b", alternates = listOf("nvidia/nemotron-3-ultra-550b-a55b")),
        )
        assertEquals("nvidia/nemotron-3-ultra-550b-a55b", upgraded.modelId)
        assertTrue(upgraded.alternateModels.contains("nvidia/nemotron-3.5-bolt-e4b"))
    }

    @Test
    fun `the real pool puts the best reachable coder first`() {
        val keys = mapOf("nvidia" to "k-nv", "groq" to "k-groq", "cloudflare" to "k-cf")
        val routes = ProviderPool.routesFor(
            providerId = "cloudflare",
            cloudBaseUrl = "",
            cloudCustomModel = "",
            keys = keys,
        )
        assertEquals("the best coder must lead: ${routes.map { it.label }}", "nvidia", routes.first().providerId)
        assertEquals(ProviderRegistry.NVIDIA_BIG_MODEL, routes.first().modelId)
        // Ranking is non-decreasing across the keyed doors.
        val ranks = routes.map { CodingRanking.rankOf(it.modelId) }
        assertEquals(ranks.sorted(), ranks)
    }

    @Test
    fun `the owner's own custom address is left exactly as he set it`() {
        val routes = ProviderPool.routesFor(
            providerId = "custom",
            cloudBaseUrl = "https://my.server/v1",
            cloudCustomModel = "my-local-coder",
            keys = mapOf("custom" to "k", "nvidia" to "k-nv"),
        )
        assertEquals("custom", routes.first().providerId)
        assertEquals("my-local-coder", routes.first().modelId)
    }
}
