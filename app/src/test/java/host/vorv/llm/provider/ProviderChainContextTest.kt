package host.vorv.llm.provider

import host.vorv.llm.CloudLlm
import host.vorv.llm.ContextWindowExceededException
import host.vorv.llm.Llm
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/**
 * A refusal that is about the MODEL, not about the door.
 *
 * The phone showed the task dying on iteration 1 with "The model cannot fit
 * this request". vLLM (the engine NVIDIA serves) says why, and how big its
 * window is:
 *
 *   "This model's maximum context length is 32768 tokens. However, you
 *    requested 300000 tokens (40000 in the messages, 260000 in the
 *    completion). Please reduce the length of the messages."
 *
 * That is a fact about the MODEL. Two things must follow from it, and the
 * old code did neither:
 *  - the door is NOT put to rest (the door is healthy — it answered), and
 *  - the chain asks a door whose model has a WIDER window.
 *
 * Source read 2026-12-30:
 *  - https://raw.githubusercontent.com/vllm-project/vllm/v0.9.2/vllm/entrypoints/openai/serving_engine.py
 */
class ProviderChainContextTest {

    private lateinit var small: MockWebServer
    private lateinit var wide: MockWebServer

    @Before
    fun setUp() {
        small = MockWebServer().apply { start() }
        wide = MockWebServer().apply { start() }
    }

    @After
    fun tearDown() {
        runCatching { small.shutdown() }
        runCatching { wide.shutdown() }
    }

    private fun contextRefusal(window: Int, requested: Int) = MockResponse()
        .setResponseCode(400)
        .setBody(
            "This model's maximum context length is $window tokens. However, you requested " +
                "$requested tokens (40000 in the messages, 260000 in the completion). " +
                "Please reduce the length of the messages.",
        )

    private fun reply(text: String) = MockResponse().setResponseCode(200).setBody(
        """{"choices":[{"message":{"content":"$text"},"finish_reason":"stop"}]}""",
    )

    private fun route(
        id: String,
        server: MockWebServer,
        model: String,
        window: Int,
    ) = ProviderChainLlm.Route(
        providerId = id,
        label = "$id · $model",
        baseUrl = server.url("/v1").toString().trimEnd('/'),
        apiKey = "key-$id",
        modelId = model,
        contextWindows = mapOf(model to window),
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
    fun `a model that is too small is a detour, not the end of the task`() = runBlocking {
        small.enqueue(contextRefusal(window = 32_768, requested = 300_000))
        wide.enqueue(reply("the wider model answered"))
        val chain = chain(
            route("small", small, "m-small", 32_768),
            route("wide", wide, "m-wide", 262_144),
        )

        val response = chain.step(messages, emptyList<Llm.ToolSpec>())

        assertEquals("the wider model answered", (response as Llm.LlmResponse.Text).content)
        assertEquals("wide · m-wide", chain.answeredBy)
    }

    @Test
    fun `a door that refused for size is healthy and is not put to rest`() = runBlocking {
        small.enqueue(contextRefusal(window = 32_768, requested = 300_000))
        wide.enqueue(reply("answered"))
        val chain = chain(
            route("small", small, "m-small", 32_768),
            route("wide", wide, "m-wide", 262_144),
        )

        chain.step(messages, emptyList<Llm.ToolSpec>())

        assertFalse("the door answered — it must not be resting", chain.router.cooling("small"))
        // The refusal is about the MODEL, so it must not even be recorded as a
        // failure of the door: the door did its job.
        assertEquals(
            "a refusal about the model's size must not be recorded against the door",
            null,
            chain.router.state("small").code,
        )
        assertEquals(
            "the door is healthy — it answered",
            ProviderRouter.Health.UNKNOWN,
            chain.router.state("small").health,
        )
    }

    @Test
    fun `a door whose model cannot hold the request is skipped, not asked`() = runBlocking {
        small.enqueue(contextRefusal(window = 32_768, requested = 300_000))
        wide.enqueue(reply("answered"))
        val chain = chain(
            route("small", small, "m-small", 32_768),
            route("alsoSmall", small, "m-also-small", 32_768),
            route("wide", wide, "m-wide", 262_144),
        )

        chain.step(messages, emptyList<Llm.ToolSpec>())

        assertEquals("the narrow second door must not be asked", 1, small.requestCount)
    }

    @Test
    fun `when every door refuses for size the typed refusal is handed on`() = runBlocking {
        small.enqueue(contextRefusal(window = 32_768, requested = 300_000))
        val chain = chain(route("small", small, "m-small", 32_768))

        val error = runCatching {
            chain.step(messages, emptyList<Llm.ToolSpec>())
        }.exceptionOrNull()

        assertTrue(
            "the provider's own refusal must be handed on, got $error",
            error is ContextWindowExceededException,
        )
        assertEquals(32_768, (error as ContextWindowExceededException).limit.maxContextTokens)
        assertTrue(
            "the reason must name the window, got ${chain.lastFailure}",
            chain.lastFailure!!.contains("32768"),
        )
    }

    @Test
    fun `the chain's own budget is the widest window it may ask`() = runBlocking {
        val chain = chain(
            route("small", small, "m-small", 32_768),
            route("wide", wide, "m-wide", 262_144),
        )

        assertEquals(262_144, chain.contextTokenBudget)
    }

    @Test
    fun `a plain bad request is still refused, not sent to another door`() = runBlocking {
        small.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":"messages[0].role is invalid"}"""))
        val chain = chain(route("strict", small, "m-strict", 262_144))

        val error = runCatching {
            chain.step(messages, emptyList<Llm.ToolSpec>())
        }.exceptionOrNull()

        if (error == null) fail("a malformed request must be refused")
    }
}
