package host.vorv.llm

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import host.vorv.llm.provider.ProviderPool
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The owner saved an NVIDIA endpoint and model under the Custom provider chip.
 * That saved route must be the one sent, with Bearer auth, the NVIDIA model id,
 * and the NVIDIA tool kwargs. A real key then reaches NVIDIA in the expected
 * request shape; a 401 from this request is the server refusing that key.
 */
class CustomProviderRequestTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `a custom saved NVIDIA route sends bearer auth, model id and tool kwargs`() = runBlocking {
        val endpoint = "https://integrate.api.nvidia.com/v1"
        val model = "nvidia/nemotron-3-ultra-550b-a55b"
        val routes = ProviderPool.routesFor(
            providerId = "custom",
            cloudBaseUrl = endpoint,
            cloudCustomModel = model,
            keys = mapOf("custom" to "nvapi-test-key"),
        )
        val route = routes.single()
        assertEquals("custom", route.providerId)
        assertEquals(endpoint, route.baseUrl)
        assertEquals(model, route.modelId)
        assertEquals("nvapi-test-key", route.apiKey)

        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"choices":[{"message":{"content":"ok"},"finish_reason":"stop"}]}""",
            ),
        )
        val llm = CloudLlm(
            apiKey = route.apiKey,
            baseUrl = server.url("/v1").toString().trimEnd('/'),
            modelName = route.modelId,
            client = OkHttpClient(),
            maxAttempts = 1,
            backoffMs = 0L,
        )
        val tool = Llm.ToolSpec(
            name = "prove_tool_use",
            description = "Call this once.",
            parameters = JsonObject().apply { addProperty("type", "object") },
        )
        llm.step(listOf(Llm.Message("user", "call it")), listOf(tool))

        val request = server.takeRequest()
        assertEquals("/v1/chat/completions", request.path)
        assertEquals("Bearer nvapi-test-key", request.getHeader("Authorization"))
        assertEquals("application/json", request.getHeader("Content-Type")?.substringBefore(';'))
        val body = JsonParser.parseString(request.body.readUtf8()).asJsonObject
        assertEquals(model, body.get("model").asString)
        val kwargs = body.getAsJsonObject("chat_template_kwargs")
        assertNotNull("the NVIDIA tool request must carry chat_template_kwargs", kwargs)
        assertTrue(kwargs.get("enable_thinking").asBoolean)
        assertTrue(kwargs.get("force_nonempty_content").asBoolean)
        assertEquals("the tool schema must be sent", 1, body.getAsJsonArray("tools").size())
    }

    @Test
    fun `a trailing slash or full endpoint in the custom URL still sends one chat path`() {
        val routes = ProviderPool.routesFor(
            providerId = "custom",
            cloudBaseUrl = "https://integrate.api.nvidia.com/v1/chat/completions/",
            cloudCustomModel = "nvidia/nemotron-3-ultra-550b-a55b",
            keys = mapOf("custom" to "nvapi-test-key"),
        )
        assertEquals(
            "https://integrate.api.nvidia.com/v1/chat/completions",
            host.vorv.llm.provider.ProviderRegistry.chatCompletionsUrl(routes.single().baseUrl),
        )
    }
}
