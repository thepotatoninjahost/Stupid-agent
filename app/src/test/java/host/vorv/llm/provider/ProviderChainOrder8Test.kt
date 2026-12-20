package host.vorv.llm.provider

import host.vorv.llm.CloudLlm
import host.vorv.llm.Llm
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/**
 * Order 8: Vorv never goes down because one cloud door is shut.
 *
 * The real failure on 2026-12-20: NVIDIA answered the saved model with HTTP
 * 400 and the body detail "Function id '...': DEGRADED function cannot be
 * invoked". The chain treated every 400 as a bad request from the owner and
 * stopped instead of asking the next door or another model at the same door.
 *
 * These tests use real local HTTP stand-ins, not a live provider.
 */
class ProviderChainOrder8Test {

    private lateinit var first: MockWebServer
    private lateinit var second: MockWebServer

    private val nvidiaDegraded =
        """{"status":400,"title":"Bad Request","detail":"Function id '948fe171-ce7a-4332-8bc0-5e14e90259f9': DEGRADED function cannot be invoked"}"""

    @Before
    fun setUp() {
        first = MockWebServer().apply { start() }
        second = MockWebServer().apply { start() }
    }

    @After
    fun tearDown() {
        runCatching { first.shutdown() }
        runCatching { second.shutdown() }
    }

    private fun reply(text: String) = MockResponse().setResponseCode(200).setBody(
        """{"choices":[{"message":{"content":"$text"},"finish_reason":"stop"}]}""",
    )

    private fun status(code: Int, body: String = """{"error":"no"}""") =
        MockResponse().setResponseCode(code).setBody(body)

    private fun route(
        id: String,
        server: MockWebServer,
        model: String = "m-$id",
        alternates: List<String> = emptyList(),
    ) = ProviderChainLlm.Route(
        providerId = id,
        label = "$id · $model",
        baseUrl = server.url("/v1").toString().trimEnd('/'),
        apiKey = "key-$id",
        modelId = model,
        alternateModels = alternates,
    )

    private fun chain(vararg routes: ProviderChainLlm.Route) = ProviderChainLlm(
        routes = routes.toList(),
        engineFor = { r ->
            CloudLlm(
                apiKey = r.apiKey,
                baseUrl = r.baseUrl,
                modelName = r.modelId,
                client = OkHttpClient(),
                maxAttempts = 1,
                backoffMs = 0L,
            )
        },
    )

    private val messages = listOf(Llm.Message("user", "hello"))

    @Test
    fun `a degraded NVIDIA 400 moves to the next provider on the same step`() = runBlocking {
        first.enqueue(status(400, nvidiaDegraded))
        second.enqueue(reply("the next door answered"))

        val chain = chain(route("nvidia", first), route("groq", second))
        val response = chain.step(messages, emptyList())

        assertEquals("the next door answered", (response as Llm.LlmResponse.Text).content)
        assertEquals("groq · m-groq", chain.answeredBy)
        assertTrue(
            "the refused door and its HTTP 400 must be named: ${chain.lastFailure}",
            (chain.lastFailure ?: "").contains("nvidia · m-nvidia") &&
                (chain.lastFailure ?: "").contains("400"),
        )
    }

    @Test
    fun `an HTTP 410 gone model moves to the next provider on the same step`() = runBlocking {
        first.enqueue(status(410, """{"error":"model is gone"}"""))
        second.enqueue(reply("answered after 410"))

        val chain = chain(route("nvidia", first), route("groq", second))
        val response = chain.step(messages, emptyList())

        assertEquals("answered after 410", (response as Llm.LlmResponse.Text).content)
        assertEquals("groq · m-groq", chain.answeredBy)
        assertTrue((chain.lastFailure ?: "").contains("410"))
    }

    @Test
    fun `a degraded model moves to another model at the same provider`() = runBlocking {
        first.enqueue(status(400, nvidiaDegraded))
        first.enqueue(reply("the other model answered"))

        val chain = chain(
            route(
                "nvidia",
                first,
                model = "nvidia/nemotron-3-ultra-550b-a55b",
                alternates = listOf("nvidia/llama-3.3-nemotron-super-49b-v1"),
            ),
            route("groq", second),
        )
        val response = chain.step(messages, emptyList())

        assertEquals("the other model answered", (response as Llm.LlmResponse.Text).content)
        assertEquals(
            "nvidia · nvidia/llama-3.3-nemotron-super-49b-v1",
            chain.answeredBy,
        )
        assertEquals("one request to the saved model and one to the other model", 2, first.requestCount)
        val firstBody = first.takeRequest().body.readUtf8()
        val secondBody = first.takeRequest().body.readUtf8()
        assertTrue("first request uses the saved model", firstBody.contains("nvidia/nemotron-3-ultra-550b-a55b"))
        assertTrue("second request uses the other model", secondBody.contains("nvidia/llama-3.3-nemotron-super-49b-v1"))
        assertEquals("the next provider was not needed", 0, second.requestCount)
    }

    @Test
    fun `a degraded 400 with tools is not mistaken for a refused tool schema`() = runBlocking {
        first.enqueue(status(400, nvidiaDegraded))
        second.enqueue(reply("the next door answered"))
        val tools = listOf(Llm.ToolSpec("ping", "ping tool", com.google.gson.JsonObject()))

        val chain = chain(route("nvidia", first), route("groq", second))
        val response = chain.step(messages, tools)

        assertEquals("the next door answered", (response as Llm.LlmResponse.Text).content)
        assertEquals("no second request without tools at the dead model", 1, first.requestCount)
    }

    @Test
    fun `a model that does not answer in time is left behind for the next model`() = runBlocking {
        first.enqueue(status(400, nvidiaDegraded))
        val chain = ProviderChainLlm(
            routes = listOf(
                route(
                    "nvidia",
                    first,
                    model = "nvidia/nemotron-3-ultra-550b-a55b",
                    alternates = listOf("model-that-hangs", "model-that-answers"),
                ),
            ),
            engineFor = { r ->
                when (r.modelId) {
                    "model-that-hangs" -> object : Llm {
                        override val label = "slow model stand-in"
                        override suspend fun step(
                            messages: List<Llm.Message>,
                            tools: List<Llm.ToolSpec>,
                        ): Llm.LlmResponse {
                            withTimeout(1L) { delay(1_000L) }
                            return Llm.LlmResponse.Text("never", done = true)
                        }
                    }
                    "model-that-answers" -> object : Llm {
                        override val label = "good model stand-in"
                        override suspend fun step(
                            messages: List<Llm.Message>,
                            tools: List<Llm.ToolSpec>,
                        ): Llm.LlmResponse = Llm.LlmResponse.Text("the next model answered", done = true)
                    }
                    else -> CloudLlm(
                        apiKey = r.apiKey,
                        baseUrl = r.baseUrl,
                        modelName = r.modelId,
                        client = OkHttpClient(),
                        maxAttempts = 1,
                        backoffMs = 0L,
                    )
                }
            },
        )

        val response = chain.step(messages, emptyList())

        assertEquals("the next model answered", (response as Llm.LlmResponse.Text).content)
        assertEquals("nvidia · model-that-answers", chain.answeredBy)
        val reason = chain.lastFailure ?: ""
        assertTrue("the dead model is named: $reason", reason.contains("nvidia · model-that-hangs"))
        assertTrue("the timeout is named: $reason", reason.contains("in time"))
    }

    @Test
    fun `NVIDIA fallback models include a live small model before the dead ones`() {
        val routes = ProviderChainLlm.routes(
            chosen = ProviderRegistry.byId("nvidia")!!,
            chosenBaseUrl = "https://integrate.api.nvidia.com/v1",
            chosenModelId = ProviderRegistry.NVIDIA_BIG_MODEL,
            keyFor = { if (it.id == "nvidia") "nv-key" else "" },
        )
        val nvidia = routes.single { it.providerId == "nvidia" }
        assertTrue(
            "the working small NVIDIA model must be an alternate: ${nvidia.alternateModels}",
            nvidia.alternateModels.contains("nvidia/nemotron-3.5-lightning-30b-a3b"),
        )
        assertEquals(
            "the live model is tried before the timed-out legacy small model",
            "nvidia/nemotron-3.5-lightning-30b-a3b",
            nvidia.alternateModels.first(),
        )
    }

    @Test
    fun `when every door fails the sentence names every door and its reason`() = runBlocking {
        first.enqueue(status(400, nvidiaDegraded))
        second.enqueue(status(410, """{"error":"model is gone"}"""))

        val chain = chain(route("nvidia", first), route("groq", second))
        try {
            chain.step(messages, emptyList())
            fail("every door failed, so the step must fail")
        } catch (e: ProviderChainExhaustedException) {
            val text = e.message ?: ""
            assertTrue("names the first door: $text", text.contains("nvidia · m-nvidia"))
            assertTrue("names the second door: $text", text.contains("groq · m-groq"))
            assertTrue("gives the first reason: $text", text.contains("400"))
            assertTrue("gives the second reason: $text", text.contains("410"))
        }
    }
}
