package host.vorv.llm.provider

import host.vorv.llm.CloudLlm
import host.vorv.llm.Llm
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 0.9.91: the provider chain's own resilience.
 *
 * Four claims, each of which was false before:
 *
 *  1. the chain's backstop for one door is LATER than the engine's own
 *     deadline — otherwise the chain cancels a working reply and rests the
 *     door for a reply that was still being written;
 *  2. a door that answers HTTP 200 with a reply Vorv cannot use is a DETOUR,
 *     not the end of the task: another door may answer;
 *  3. when no door answers, the REAL cause survives — and an exhausted chain
 *     whose failures can pass (a timeout, a 429, a 5xx) is worth another
 *     try, while one that cannot pass is not;
 *  4. a door that refused its key rests for a BOUNDED time and is asked
 *     again, instead of being out of the pool for a hundred years.
 */
class ProviderChainResilienceTest {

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

    private fun chain(
        vararg routes: ProviderChainLlm.Route,
        router: ProviderRouter = ProviderRouter(),
    ) = ProviderChainLlm(
        routes = routes.toList(),
        router = router,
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

    /**
     * Claim 1: the chain's backstop must be strictly later than the engine's
     * own deadline. When the two were equal, the chain's wrapper fired first,
     * the engine's own "it did not answer in time" never arrived, and the door
     * was rested for a reply that was still being written.
     */
    @Test
    fun `the chain's backstop is later than the engine's own deadline`() {
        assertTrue(
            "the chain must not cancel a reply the engine is still waiting for: " +
                "${ProviderChainLlm.DEFAULT_PER_ROUTE_BUDGET_MS} vs ${CloudLlm.REQUEST_BUDGET_MS}",
            ProviderChainLlm.DEFAULT_PER_ROUTE_BUDGET_MS > CloudLlm.REQUEST_BUDGET_MS,
        )
    }

    /**
     * Claim 2: a malformed HTTP 200 at one door is a detour. The old code
     * rethrew it at once, so the task died on the first door even when a
     * second door was standing there with a good answer.
     */
    @Test
    fun `a malformed 200 at one door falls over to the next door`() = runBlocking {
        first.enqueue(MockResponse().setResponseCode(200).setBody("<html>gateway</html>"))
        second.enqueue(reply("the second door answered"))
        val chain = chain(route("broken", first), route("working", second))

        val response = chain.step(messages, emptyList<Llm.ToolSpec>())

        assertEquals("the second door answered", (response as Llm.LlmResponse.Text).content)
        assertEquals("working · m-working", chain.answeredBy)
        assertFalse("a 200 must not put the door to rest", chain.router.cooling("broken"))
    }

    /**
     * Claim 3: when EVERY door answers a malformed 200, the real cause is
     * kept — not swallowed by a generic "no provider could answer".
     */
    @Test
    fun `when every door answers a malformed 200 the real cause is kept`() = runBlocking {
        first.enqueue(MockResponse().setResponseCode(200).setBody("<html>gateway</html>"))
        val chain = chain(route("alive", first))

        val error = runCatching { chain.step(messages, emptyList<Llm.ToolSpec>()) }.exceptionOrNull()

        assertTrue("the real cause must be kept, got $error", error is host.vorv.llm.NonRetryableLlmException)
        assertTrue(error!!.message!!.contains("not a completion object"))
        assertNull(chain.answeredBy)
    }

    /**
     * Claim 3: a chain that ran out of TIME is worth another try. The old code
     * called every exhausted chain deterministic, so a provider's bad minute
     * ended the owner's task.
     */
    @Test
    fun `an exhausted chain of provider outages is worth another try`() = runBlocking {
        first.enqueue(status(503))
        second.enqueue(status(503))
        val chain = chain(route("a", first), route("b", second))

        val error = runCatching { chain.step(messages, emptyList<Llm.ToolSpec>()) }.exceptionOrNull()

        assertTrue("expected an exhausted chain, got $error", error is ProviderChainExhaustedException)
        assertFalse(
            "a provider's own outage can pass — the chain must not be final",
            (error as ProviderChainExhaustedException).deterministic,
        )
    }

    /**
     * Claim 3: a chain that ran out of KEY is not worth another try.
     */
    @Test
    fun `an exhausted chain of refused keys is not worth another try`() = runBlocking {
        first.enqueue(status(401, """{"error":"invalid api key"}"""))
        second.enqueue(status(403, """{"error":"forbidden"}"""))
        val chain = chain(route("a", first), route("b", second))

        val error = runCatching { chain.step(messages, emptyList<Llm.ToolSpec>()) }.exceptionOrNull()

        assertTrue("expected an exhausted chain, got $error", error is ProviderChainExhaustedException)
        assertTrue(
            "a refused key cannot be fixed by asking again",
            (error as ProviderChainExhaustedException).deterministic,
        )
    }

    /**
     * Claim 4: a door that refused its key comes back. The old rest was a
     * hundred years, so one 401 — or one 403 from a gateway that was briefly
     * unhappy — took the door out of the pool for good.
     */
    @Test
    fun `a door that refused its key is asked again after its rest`() = runBlocking {
        var now = 1_700_000_000_000L
        val router = ProviderRouter(clock = { now })
        val chain = chain(route("wrongkey", first), router = router)
        first.enqueue(status(401, """{"error":"invalid api key"}"""))

        runCatching { chain.step(messages, emptyList<Llm.ToolSpec>()) }
        assertTrue("the door must rest right after the refusal", router.isResting("wrongkey"))
        assertEquals("the door must have been asked once", 1, first.requestCount)

        // 31 minutes later: the door is asked again, and this time it answers.
        now += 31L * 60_000L
        first.enqueue(reply("the door came back"))
        val response = chain.step(messages, emptyList<Llm.ToolSpec>())

        assertEquals("the door came back", (response as Llm.LlmResponse.Text).content)
        assertEquals("the door must have been asked twice", 2, first.requestCount)
    }

    /**
     * The conservative fallback for a model nobody has documented: 32 768
     * tokens, not the flat 100 000 the app used to guess. A request sized for
     * 100k tokens is refused by a 32k model, and the task dies at iteration 1.
     */
    @Test
    fun `an undocumented model is sized for the conservative window`() {
        val chain = chain(route("unknown", first, model = "some-model-nobody-documented"))

        assertEquals(ModelWindows.UNKNOWN_MODEL_WINDOW, chain.contextTokenBudget)
        assertEquals(32_768, chain.contextTokenBudget)
    }
}
