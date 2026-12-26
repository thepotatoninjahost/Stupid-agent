package host.vorv.llm.provider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The route builder must pick the best-ranked model among the free models a
 * door is KNOWN to serve — and never a paid one. The live model list is the
 * evidence; the benchmark order only decides among the ids that remain.
 */
class ProviderPoolCatalogTest {

    private fun entry(id: String, free: Boolean = true, priceKnown: Boolean = true) =
        ModelCatalog.Entry(id = id, free = free, priceKnown = priceKnown)

    private fun catalogFor(providerId: String, vararg entries: ModelCatalog.Entry) =
        ModelCatalog().apply {
            rememberForTest(ModelCatalog.Listing(providerId, entries.toList(), fetchedAt = 1L))
        }

    private val keys = mapOf("nvidia" to "nv-key", "groq" to "gq-key")

    private fun routes(catalog: ModelCatalog?, router: ProviderRouter? = null) =
        ProviderPool.routesFor(
            providerId = "nvidia",
            cloudBaseUrl = "",
            cloudCustomModel = "",
            keys = keys,
            catalog = catalog,
            router = router,
        )

    @Test
    fun `a better-ranked free model the door really lists is chosen`() {
        // Groq's curated default is Qwen 3.8 27B (rank 3). Its live list also
        // has DeepSeek V4.1 (rank 1), which is free. The best coder must win.
        val catalog = catalogFor(
            "groq",
            entry("qwen/qwen3.8-27b"),
            entry("deepseek-v4.1"),
        )

        val groq = routes(catalog).first { it.providerId == "groq" }

        assertEquals("the stronger free model is used", "deepseek-v4.1", groq.modelId)
    }

    @Test
    fun `a known-paid listed model is never used, even when it ranks best`() {
        val catalog = catalogFor(
            "groq",
            entry("qwen/qwen3.8-27b"),
            entry("deepseek-v4.1", free = false, priceKnown = true),
        )

        val groq = routes(catalog).first { it.providerId == "groq" }

        assertEquals("the free curated model stays", "qwen/qwen3.8-27b", groq.modelId)
        assertFalse(
            "the paid id must not appear, not even as an alternate: ${groq.alternateModels}",
            groq.alternateModels.contains("deepseek-v4.1"),
        )
    }

    @Test
    fun `an unknown-price listed model counts as usable, a known-paid one does not`() {
        val catalog = catalogFor(
            "groq",
            entry("qwen/qwen3.8-27b"),
            entry("mystery-free-model", free = false, priceKnown = false),
            entry("known-paid-model", free = false, priceKnown = true),
        )

        val groq = routes(catalog).first { it.providerId == "groq" }
        val all = listOf(groq.modelId) + groq.alternateModels

        assertTrue("an unknown price is not 'paid'", all.contains("mystery-free-model"))
        assertFalse("a known-paid id is dropped", all.contains("known-paid-model"))
    }

    @Test
    fun `a model the router has rested is skipped, and a free listed one is used instead`() {
        val catalog = catalogFor(
            "groq",
            entry("qwen/qwen3.8-27b"),
            entry("deepseek-v4.1"),
        )
        val router = ProviderRouter()
        router.recordModel("groq", "deepseek-v4.1", 404)

        val groq = routes(catalog, router).firstOrNull { it.providerId == "groq" }

        assertNotNull("the door still has a working free model", groq)
        assertFalse(
            "the resting model is not put first: ${groq!!.modelId}",
            groq.modelId == "deepseek-v4.1",
        )
        assertEquals("qwen/qwen3.8-27b", groq.modelId)
    }

    @Test
    fun `without a live list the curated choice is unchanged`() {
        val nvidia = routes(catalog = null).first { it.providerId == "nvidia" }

        assertEquals(ProviderRegistry.NVIDIA_BIG_MODEL, nvidia.modelId)
    }

    @Test
    fun `a door's model is never sent to another door's saved address`() {
        // 2026-12-26, the owner's screenshot: NVIDIA's key and NVIDIA's model,
        // HTTP 404. A stale address from the previously selected door is one
        // way to get exactly that, so the preset address wins here.
        val routes = ProviderPool.routesFor(
            providerId = "nvidia",
            cloudBaseUrl = "https://api.groq.com/openai/v1",
            cloudCustomModel = ProviderRegistry.NVIDIA_BIG_MODEL,
            keys = mapOf("nvidia" to "nv-key"),
        )

        assertEquals(
            "https://integrate.api.nvidia.com/v1",
            routes.first { it.providerId == "nvidia" }.baseUrl,
        )
    }

    @Test
    fun `the owner's own address for the chosen door is kept`() {
        val routes = ProviderPool.routesFor(
            providerId = "nvidia",
            cloudBaseUrl = "https://mine.test/v1",
            cloudCustomModel = "my-model",
            keys = mapOf("nvidia" to "nv-key"),
        )

        assertEquals("https://mine.test/v1", routes.first { it.providerId == "nvidia" }.baseUrl)
    }

    @Test
    fun `the chosen door still upgrades to the best model among the free ones`() {
        // A door whose curated default is weaker than another free model it
        // lists must send the stronger one first.
        val catalog = catalogFor(
            "nvidia",
            entry(ProviderRegistry.NVIDIA_BIG_MODEL),
            entry("deepseek-v4.1"),
        )

        val nvidia = routes(catalog).first { it.providerId == "nvidia" }

        // Nemotron 550B still ranks above DeepSeek V4.1, so it stays first.
        assertEquals(ProviderRegistry.NVIDIA_BIG_MODEL, nvidia.modelId)
        assertTrue(
            "the other free model is kept as a working fallback: ${nvidia.alternateModels}",
            nvidia.alternateModels.contains("deepseek-v4.1"),
        )
    }
}
