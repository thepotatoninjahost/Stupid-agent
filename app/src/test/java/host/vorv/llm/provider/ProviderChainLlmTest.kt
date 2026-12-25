package host.vorv.llm.provider

import host.vorv.llm.CloudLlm
import host.vorv.llm.Llm
import host.vorv.llm.LlmHttpException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/**
 * Gate 0: two independent providers, one broken, chat still answers — and the
 * label names the one that actually answered.
 */
class ProviderChainLlmTest {

    private lateinit var first: MockWebServer
    private lateinit var second: MockWebServer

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

    private fun route(id: String, server: MockWebServer, model: String = "m-$id") = ProviderChainLlm.Route(
        providerId = id,
        label = "$id · $model",
        baseUrl = server.url("/v1").toString().trimEnd('/'),
        apiKey = "key-$id",
        modelId = model,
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

    private val messages = listOf(Llm.Message("user", "hi"))

    @Test
    fun `a dead first provider is a detour, not the end of the task`() = runBlocking {
        first.enqueue(status(503))
        second.enqueue(reply("the second provider answered"))
        val chain = chain(route("broken", first), route("working", second))

        val response = chain.step(messages, emptyList<Llm.ToolSpec>())

        assertEquals("the second provider answered", (response as Llm.LlmResponse.Text).content)
        assertEquals("working · m-working", chain.answeredBy)
        assertTrue("the label must name the provider that answered", chain.label.startsWith("working · "))
        assertTrue("the reason must be kept", chain.lastFailure!!.contains("broken · m-broken"))
    }

    @Test
    fun `a refused key at one provider falls over to the other`() = runBlocking {
        first.enqueue(status(401, """{"error":"invalid api key"}"""))
        second.enqueue(reply("answered anyway"))
        val chain = chain(route("wrongkey", first), route("goodkey", second))

        chain.step(messages, emptyList<Llm.ToolSpec>())

        assertEquals("goodkey · m-goodkey", chain.answeredBy)
        assertTrue(chain.lastFailure!!.contains("refused the key"))
    }

    @Test
    fun `a malformed 200 reply is rethrown as itself and does not rest the door`() = runBlocking {
        // 0.9.54 real-screen: a 200 non-JSON reply was recorded as a dead
        // address, rested the only door for 60 s, and the next send said
        // "Every free door is resting right now" instead of the real failure.
        first.enqueue(MockResponse().setResponseCode(200).setBody("<html>gateway</html>"))
        val chain = chain(route("alive", first))

        val error = runCatching {
            chain.step(messages, emptyList<Llm.ToolSpec>())
        }.exceptionOrNull()

        assertTrue("the real failure must be kept, got $error", error is host.vorv.llm.NonRetryableLlmException)
        assertTrue(error!!.message!!.contains("not a completion object"))
        assertFalse("an HTTP 200 reply must not put the door to rest", chain.router.cooling("alive"))
        assertEquals(200, chain.router.state("alive").code)
    }

    @Test
    fun `a malformed request is not retried at another provider`() = runBlocking {
        first.enqueue(status(400, """{"error":"messages[0].role is invalid"}"""))
        val chain = chain(route("strict", first), route("other", second))

        try {
            chain.step(messages, emptyList<Llm.ToolSpec>())
            fail("a request every provider would reject must be rethrown")
        } catch (e: LlmHttpException) {
            assertEquals(400, e.code)
        }
        assertEquals("the second provider must not be called", 0, second.requestCount)
        assertNull(chain.answeredBy)
    }

    @Test
    fun `when no provider answers the error names each one and why`() = runBlocking {
        first.enqueue(status(429))
        second.enqueue(status(402, """{"error":"insufficient balance"}"""))
        val chain = chain(route("busy", first), route("broke", second))

        try {
            chain.step(messages, emptyList<Llm.ToolSpec>())
            fail("every provider failed, so the step must fail")
        } catch (e: RuntimeException) {
            val text = e.message ?: ""
            assertTrue(text, text.contains("busy · m-busy"))
            assertTrue(text, text.contains("broke · m-broke"))
            assertTrue("the sentence is not a shrug", text.contains("No provider could answer"))
        }
        assertNull("nothing answered, so nothing is named", chain.answeredBy)
    }

    /**
     * #94: the router recorded health and cooldowns, but step() always walked
     * the fixed list, so a provider that had just failed was tried first again
     * on the very next step. The order is now read from the router each step.
     */
    @Test
    fun `a provider that just failed is not tried first on the next step`() = runBlocking {
        first.enqueue(status(503))
        second.enqueue(reply("step one"))
        val chain = chain(route("broken", first), route("working", second))

        chain.step(messages, emptyList())
        // Second step: the cooling provider may be tried again, but only after
        // the healthy one. If it is tried first again, first.requestCount is 2.
        first.enqueue(status(503))
        second.enqueue(reply("step two"))
        val response = chain.step(messages, emptyList())

        assertEquals("step two", (response as Llm.LlmResponse.Text).content)
        assertEquals("the failed provider must not be tried first again", 1, first.requestCount)
        assertEquals(2, second.requestCount)
    }

    @Test
    fun `a provider that refused the key is not tried first again`() = runBlocking {
        first.enqueue(status(401, """{"error":"invalid api key"}"""))
        second.enqueue(reply("step one"))
        val chain = chain(route("wrongkey", first), route("goodkey", second))

        chain.step(messages, emptyList())
        first.enqueue(status(401, """{"error":"invalid api key"}"""))
        second.enqueue(reply("step two"))
        val response = chain.step(messages, emptyList())

        assertEquals("step two", (response as Llm.LlmResponse.Text).content)
        assertEquals("the refused-key provider must not be retried first", 1, first.requestCount)
    }

    @Test
    fun `a provider without a key is never called`() = runBlocking {
        second.enqueue(reply("only one answer"))
        val keyless = route("nokey", first).copy(apiKey = "")
        val chain = chain(keyless, route("withkey", second))

        chain.step(messages, emptyList<Llm.ToolSpec>())

        assertEquals(0, first.requestCount)
        assertEquals("withkey · m-withkey", chain.answeredBy)
    }

    @Test
    fun `the route builder puts the chosen provider first and only keyed ones after it`() {
        val keys = mapOf("nvidia" to "okey", "huggingface" to "hkey")
        val routes = ProviderChainLlm.routes(
            chosen = ProviderRegistry.byId(ProviderRegistry.DEFAULT_ID)!!,
            chosenBaseUrl = "https://integrate.api.nvidia.com/v1",
            chosenModelId = "qwen/qwen3-coder",
            keyFor = { keys[it.id] ?: "" },
        )

        assertEquals("nvidia", routes.first().providerId)
        assertEquals("qwen/qwen3-coder", routes.first().modelId)
        assertEquals(listOf("nvidia", "huggingface"), routes.map { it.providerId })
        assertTrue("the model must be named", routes[1].label.contains("·"))
        assertTrue("a keyed provider keeps its own address", routes[1].baseUrl.contains("huggingface.co"))
    }

    /**
     * #240: the removed id was the first route on every task, so every run
     * began with a 404. It must be replaced by the chosen provider's default.
     */
    @Test
    fun `a removed saved model is replaced, not sent first`() {
        val routes = ProviderChainLlm.routes(
            chosen = ProviderRegistry.byId(ProviderRegistry.DEFAULT_ID)!!,
            chosenBaseUrl = "https://integrate.api.nvidia.com/v1",
            chosenModelId = "openai/gpt-oss-20b",
            keyFor = { if (it.id == ProviderRegistry.DEFAULT_ID) "k" else "" },
        )
        // The pool order now decides which door is first, so the saved model
        // is checked on the door it belongs to.
        val chosen = routes.first { it.providerId == ProviderRegistry.DEFAULT_ID }
        assertFalse(
            "a removed model must never be sent: ${chosen.modelId}",
            ProviderRegistry.isRemovedModelId(chosen.modelId),
        )
        assertEquals("nvidia/nemotron-3-ultra-550b-a55b", chosen.modelId)
    }

    @Test
    fun `a removed fallback suggestion is skipped`() {
        val keys = mapOf("nvidia" to "okey", "huggingface" to "hkey")
        val routes = ProviderChainLlm.routes(
            chosen = ProviderRegistry.byId(ProviderRegistry.DEFAULT_ID)!!,
            chosenBaseUrl = "https://integrate.api.nvidia.com/v1",
            chosenModelId = "qwen/qwen3-coder",
            keyFor = { keys[it.id] ?: "" },
            modelFor = { "glm-4.6" },
        )
        assertTrue("a removed model is not a route", routes.none { ProviderRegistry.isRemovedModelId(it.modelId) })
        assertEquals(
            "the fallback keeps the provider's own live suggestion",
            "deepseek-ai/DeepSeek-V4.1-Flash:fastest",
            routes.first { it.providerId == "huggingface" }.modelId,
        )
    }

    /**
     * A 550B reasoning model writing a whole file can take more than 45 s to
     * answer one tool call. The chain's per-door cut must not be shorter than
     * the engine's own request budget (CloudLlm.REQUEST_BUDGET_MS): otherwise
     * a working reply is thrown away, the only keyed door is put to rest, and
     * the kernel ends the task on iteration 1.
     */
    @Test
    fun `a slow reply that is inside the engine budget is not cut off`() = runTest {
        val chain = ProviderChainLlm(
            routes = listOf(
                ProviderChainLlm.Route(
                    providerId = "nvidia",
                    label = "NVIDIA · nvidia/nemotron-3-ultra-550b-a55b",
                    baseUrl = "https://example.invalid/v1",
                    apiKey = "key-nvidia",
                    modelId = "nvidia/nemotron-3-ultra-550b-a55b",
                ),
            ),
            engineFor = {
                object : Llm {
                    override val label = "slow cloud stand-in"
                    override suspend fun step(
                        messages: List<Llm.Message>,
                        tools: List<Llm.ToolSpec>,
                    ): Llm.LlmResponse {
                        delay(60_000L) // 60 s of model time, inside the engine's 150 s budget
                        return Llm.LlmResponse.Text("the 550B model answered", done = true)
                    }
                }
            },
        )

        val response = chain.step(messages, emptyList())

        assertEquals("the 550B model answered", (response as Llm.LlmResponse.Text).content)
        assertEquals("NVIDIA · nvidia/nemotron-3-ultra-550b-a55b", chain.answeredBy)
        assertNull("a door that answered must not be put to rest", chain.router.restingUntil("nvidia"))
    }

    @Test
    fun `a chain with no providers is refused instead of answering into the void`() {
        try {
            ProviderChainLlm(emptyList())
            fail("an empty chain cannot answer anything")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("at least one"))
        }
    }
}
