package host.vorv.llm.provider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The owner pays for nothing: no paid model may ever be selected. */
class FreeModelsTest {

    @Test
    fun `openrouter passes only its zero-price ids`() {
        assertTrue(FreeModels.isFree("openrouter", "openrouter/free"))
        assertTrue(FreeModels.isFree("openrouter", "nvidia/nemotron-3-ultra-550b-a55b:free"))
        assertTrue(FreeModels.isFree("openrouter", "google/gemma-4-31b-it:free".uppercase()))
        assertFalse(FreeModels.isFree("openrouter", "anthropic/claude-sonnet"))
        assertFalse(FreeModels.isFree("openrouter", "openai/gpt-4o"))
    }

    @Test
    fun `a free-tier door uses any model it serves`() {
        assertTrue(FreeModels.isFree("nvidia", ProviderRegistry.NVIDIA_BIG_MODEL))
        // A saved model on a no-card free door is not silently downgraded.
        assertTrue(FreeModels.isFree("nvidia", "qwen/qwen3-coder"))
        assertTrue(FreeModels.isFree("groq", "qwen/qwen3.8-27b"))
    }

    @Test
    fun `hugging face is never free because it sells credits`() {
        assertFalse(FreeModels.isFree("huggingface", "deepseek-ai/DeepSeek-V4.1-Flash:fastest"))
        assertFalse(ProviderRegistry.byId("huggingface")!!.freeTier)
    }

    @Test
    fun `the owner's custom address and the keyless doors are left alone`() {
        assertTrue(FreeModels.isFree("custom", "my-own-model"))
        assertTrue(FreeModels.isFree(ProviderRegistry.KILO_ID, "anything"))
        assertTrue(FreeModels.isFree(ProviderRegistry.POLLINATIONS_ID, "openai-fast"))
        assertTrue(FreeModels.doorIsFree(ProviderRegistry.POLLINATIONS_ID))
    }

    @Test
    fun `the new keyed Cohere door is free on its trial key`() {
        assertTrue(FreeModels.isFree("cohere", "command-a-plus-05-2026"))
        assertTrue(FreeModels.isFree("cohere", "north-mini-code-1.0"))
        assertTrue(FreeModels.doorIsFree("cohere"))
    }

    @Test
    fun `a blank id is never free`() {
        assertFalse(FreeModels.isFree("nvidia", ""))
        assertFalse(FreeModels.isFree("nvidia", "   "))
    }

    @Test
    fun `firstFree skips a paid id and takes the first free one`() {
        assertEquals(
            "free-model:free",
            FreeModels.firstFree("openrouter", listOf("paid-model", "free-model:free")),
        )
        assertEquals(null, FreeModels.firstFree("openrouter", listOf("paid-a", "paid-b")))
    }

    @Test
    fun `a saved paid openrouter model never reaches the send path`() {
        val routes = ProviderPool.routesFor(
            providerId = "openrouter",
            cloudBaseUrl = "",
            cloudCustomModel = "anthropic/claude-sonnet",
            keys = mapOf("openrouter" to "k-or"),
        )
        val model = routes.first().modelId
        assertTrue("$model must be free", FreeModels.isFree("openrouter", model))
        assertTrue(routes.flatMap { listOf(it.modelId) + it.alternateModels }
            .all { FreeModels.isFree("openrouter", it) })
    }

    @Test
    fun `a keyed door that is not free is left out of the routes`() {
        val routes = ProviderPool.routesFor(
            providerId = "huggingface",
            cloudBaseUrl = "",
            cloudCustomModel = "",
            keys = mapOf("huggingface" to "k-hf"),
        )
        assertTrue(
            "a not-free door must never be a route: ${routes.map { it.providerId }}",
            routes.none { it.providerId == "huggingface" },
        )
    }

    @Test
    fun `a saved model on a free door is kept, not swapped`() {
        val routes = ProviderChainLlm.routes(
            chosen = ProviderRegistry.byId(ProviderRegistry.DEFAULT_ID)!!,
            chosenBaseUrl = "https://integrate.api.nvidia.com/v1",
            chosenModelId = "qwen/qwen3-coder",
            keyFor = { if (it.id == ProviderRegistry.DEFAULT_ID) "k" else "" },
        )
        assertEquals("qwen/qwen3-coder", routes.first().modelId)
    }
}
