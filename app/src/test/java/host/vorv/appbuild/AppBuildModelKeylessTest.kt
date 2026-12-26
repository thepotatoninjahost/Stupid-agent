package host.vorv.appbuild

import host.vorv.llm.provider.ProviderPool
import host.vorv.llm.provider.ProviderRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Order 11: a live job failed because AppJob handed the keyless Kilo route to
 * CloudLlm without its provider, so CloudLlm said "requires an API key" for a
 * door that needs no key. Production passes the keyless route through
 * selectedRoutes (ProviderPool.routesFor(..., includeKeyless = true)); AppJob
 * must resolve that route to the keyless provider.
 *
 * Fails on the old code: AppJob built CloudLlm without any provider and there
 * was no providerForRoute.
 */
class AppBuildModelKeylessTest {

    @Test
    fun `the keyless route from the provider pool resolves to a door that needs no key`() {
        val routes = ProviderPool.routesFor(
            providerId = ProviderRegistry.DEFAULT_ID,
            cloudBaseUrl = "",
            cloudCustomModel = "",
            keys = emptyMap(),
            includeKeyless = true,
        )
        val kiloRoute = routes.firstOrNull { it.providerId == ProviderRegistry.KILO_ID }
        assertNotNull("the provider pool must offer the keyless door: ${routes.map { it.label }}", kiloRoute)
        assertEquals("", kiloRoute!!.apiKey)
        assertTrue("the keyless route must be marked key-optional", kiloRoute.keyOptional)
        assertEquals(
            "the keyless doors are tried after keyed doors",
            listOf("kilo", "pollinations"),
            routes.takeLast(2).map { it.providerId },
        )

        // The second keyless door must resolve to its own provider too.
        val pollinationsRoute = routes.last { it.providerId == ProviderRegistry.POLLINATIONS_ID }
        val pollinationsBuild = AppBuildModel.Route(
            label = pollinationsRoute.label,
            baseUrl = pollinationsRoute.baseUrl,
            model = pollinationsRoute.modelId,
            key = pollinationsRoute.apiKey,
        )
        val pollinationsProvider = AppJob.providerForRoute(pollinationsBuild)
        assertNotNull("AppJob must resolve the Pollinations route to its provider", pollinationsProvider)
        assertFalse("Pollinations needs no key", pollinationsProvider!!.needsKey)
        assertEquals("https://text.pollinations.ai/openai", pollinationsProvider.baseUrl)

        val buildRoute = AppBuildModel.Route(
            label = kiloRoute.label,
            baseUrl = kiloRoute.baseUrl,
            model = kiloRoute.modelId,
            key = kiloRoute.apiKey,
        )
        val provider = AppJob.providerForRoute(buildRoute)
        assertNotNull("AppJob must resolve the keyless route to its provider", provider)
        assertFalse("CloudLlm only allows an empty key when the provider needs no key", provider!!.needsKey)
        assertEquals("https://ai-gateway.kilo.ai/api/v1", provider.baseUrl)
        assertTrue("a keyless route uses its free default model", buildRoute.model.contains("free"))
    }

    @Test
    fun `a keyed nvidia route still resolves to a provider that needs a key`() {
        val route = AppBuildModel.Route(
            label = "NVIDIA",
            baseUrl = "https://integrate.api.nvidia.com/v1",
            model = "qwen/qwen4-35b-a3b",
            key = "test-key",
        )
        val provider = AppJob.providerForRoute(route)
        assertNotNull("an nvidia route must resolve to the NVIDIA provider", provider)
        assertTrue("the NVIDIA door needs an owner key", provider!!.needsKey)
    }

    @Test
    fun `a keyed-only list never invents a keyless route`() {
        assertTrue(AppBuildModel.routes(emptyList()) { "" }.isEmpty())
    }
}
