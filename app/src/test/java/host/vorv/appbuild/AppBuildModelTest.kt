package host.vorv.appbuild

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppBuildModelTest {

    @Test
    fun `the primary is the free 550B model, then its two same-door fallbacks`() {
        val routes = AppBuildModel.routes { id -> if (id == "nvidia") "k" else "" }
        assertEquals(AppBuildModel.PRIMARY, routes[0].model)
        assertEquals(AppBuildModel.FALLBACKS, routes.drop(1).take(2).map { it.model })
        assertTrue(routes[0].baseUrl.startsWith("https://integrate.api.nvidia.com/"))
    }

    @Test
    fun `a door with no key is never offered`() {
        assertTrue(AppBuildModel.routes { "" }.isEmpty())
    }

    @Test
    fun `the selected provider route is offered even when its key is saved under custom`() {
        val chosen = AppBuildModel.Route(
            label = "Custom / self-hosted · ${AppBuildModel.PRIMARY}",
            baseUrl = "https://integrate.api.nvidia.com/v1",
            model = AppBuildModel.PRIMARY,
            key = "k",
        )
        val routes = AppBuildModel.routes(listOf(chosen)) { "" }
        assertEquals("the selected custom route must be first", chosen, routes.first())
    }

    @Test
    fun `the free pool follows the NVIDIA routes, each with its own key`() {
        val routes = AppBuildModel.routes { id -> if (id == "nvidia" || id == "groq") "k" else "" }
        assertTrue(routes.size >= 4)
        assertTrue(routes.takeLast(1).first().label.contains("Groq"))
    }

    @Test
    fun `a model id is read from the real models list shape`() {
        val body = """{"data":[{"id":"nvidia/nemotron-3-ultra-550b-a55b"},{"id":"x"}]}"""
        assertTrue(AppBuildModel.idsInModels(body).contains(AppBuildModel.PRIMARY))
        assertTrue(AppBuildModel.idsInModels("not json").isEmpty())
    }

    @Test
    fun `a real tool call proves the model, prose does not`() {
        val call = """
            {"choices":[{"message":{"content":"","tool_calls":[
              {"id":"1","type":"function","function":{"name":"prove_tool_use","arguments":"{}"}}
            ]}}]}
        """.trimIndent()
        assertTrue(AppBuildModel.provesToolCall(call))
        val text = """{"choices":[{"message":{"content":"I would call it."}}]}"""
        assertFalse(AppBuildModel.provesToolCall(text))
        assertFalse(AppBuildModel.provesToolCall("<html>"))
    }

    @Test
    fun `the proof line reports a fallback instead of hiding it`() {
        assertTrue(
            AppBuildModel.proofLine(true, "b", "a").contains("fell back from a"),
        )
        assertTrue(AppBuildModel.proofLine(false, "b").contains("no model proved"))
    }
}
