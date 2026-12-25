package host.vorv.llm

import host.vorv.llm.provider.ProviderChainLlm
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * #106: `require(apiKey.isNotBlank())` ran BEFORE the provider chain was built,
 * so an owner whose key is on a fallback provider (and not on the chosen one)
 * was refused even though the chain had a working route.
 */
class EngineRepositoryChainKeyTest {

    private fun route(id: String, key: String) = ProviderChainLlm.Route(
        providerId = id,
        label = "$id · model-$id",
        baseUrl = "https://example.test/$id",
        apiKey = key,
        modelId = "model-$id",
    )

    @Test
    fun `a key on a fallback provider is enough to build the chain`() {
        val repository = EngineRepository()

        val engine = repository.engine(
            apiKey = "", // the chosen provider has no key
            baseUrl = "https://openrouter.ai/api/v1",
            customModel = "openrouter/free",
            providerFallbacks = listOf(route("chosen", ""), route("fallback", "fallback-key")),
        )

        assertTrue("the chain is the working route: $engine", engine is ProviderChainLlm)
    }

    @Test
    fun `a key nowhere is still refused before any request`() {
        val repository = EngineRepository()

        try {
            repository.engine(
                apiKey = "",
                baseUrl = "https://openrouter.ai/api/v1",
                customModel = "openrouter/free",
                providerFallbacks = listOf(route("chosen", ""), route("fallback", "")),
            )
            fail("with no key anywhere the send path must refuse")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!, e.message!!.contains("needs a provider key"))
        }
    }
}
