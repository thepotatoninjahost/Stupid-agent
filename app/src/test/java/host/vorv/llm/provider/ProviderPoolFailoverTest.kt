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
 * The owner's new rule: Vorv must never stop because one free door closed.
 *
 * These tests are about the WORK, not about an error being caught:
 *  - a request that three providers refuse must finish, unchanged, at the fourth;
 *  - a door whose daily quota is used up must not be knocked on again;
 *  - a door with no key must be skipped, never called and failed;
 *  - a door that does not answer in time is a detour, not the end of the task.
 *
 * The four servers are stand-ins: each is a real HTTP server on this machine
 * that answers with the status and body a real provider sends. No live provider
 * was called from here, and none could be.
 */
class ProviderPoolFailoverTest {

    private lateinit var a: MockWebServer
    private lateinit var b: MockWebServer
    private lateinit var c: MockWebServer
    private lateinit var d: MockWebServer

    @Before
    fun setUp() {
        a = MockWebServer().apply { start() }
        b = MockWebServer().apply { start() }
        c = MockWebServer().apply { start() }
        d = MockWebServer().apply { start() }
    }

    @After
    fun tearDown() {
        listOf(a, b, c, d).forEach { runCatching { it.shutdown() } }
    }

    private fun reply(text: String) = MockResponse().setResponseCode(200).setBody(
        """{"choices":[{"message":{"content":"$text"},"finish_reason":"stop"}]}""",
    )

    private fun status(code: Int, body: String = """{"error":"no"}""") =
        MockResponse().setResponseCode(code).setBody(body)

    private fun route(id: String, server: MockWebServer) = ProviderChainLlm.Route(
        providerId = id,
        label = "$id · m-$id",
        baseUrl = server.url("/v1").toString().trimEnd('/'),
        apiKey = "key-$id",
        modelId = "m-$id",
    )

    private fun chain(
        vararg routes: ProviderChainLlm.Route,
        router: ProviderRouter = ProviderRouter(),
    ) = ProviderChainLlm(
        routes = routes.toList(),
        router = router,
        engineFor = { r ->
            if (r.providerId == "slow") slowEngine(r.modelId) else CloudLlm(
                apiKey = r.apiKey,
                baseUrl = r.baseUrl,
                modelName = r.modelId,
                client = OkHttpClient(),
                maxAttempts = 1,
                backoffMs = 0L,
            )
        },
    )

    /** A provider that accepts the call and never answers in time. */
    private fun slowEngine(name: String): Llm = object : Llm {
        override val label: String get() = "$name (slow stand-in)"
        override suspend fun step(
            messages: List<Llm.Message>,
            tools: List<Llm.ToolSpec>,
        ): Llm.LlmResponse {
            // The real engine has its own deadline; this is the same shape:
            // a TimeoutCancellationException raised inside the engine.
            withTimeout(1L) { delay(1_000L) }
            return Llm.LlmResponse.Text("never", done = true)
        }
    }

    private val work = listOf(
        Llm.Message("system", "You are Vorv."),
        Llm.Message("user", "Fix the failing test in ReadmeTest"),
        Llm.Message(
            "assistant", "",
            toolCalls = listOf(Llm.ToolCall("call-1", "file_read", """{"path":"ReadmeTest.kt"}""")),
        ),
        Llm.Message("tool", "class ReadmeTest { /* ... */ }", toolCallId = "call-1"),
    )

    // ---- The owner's first proof: three doors refuse, the fourth answers, the
    // ---- same request finishes, with the same messages and the same result.

    @Test
    fun `three providers refuse and the fourth finishes the same request`() = runBlocking {
        a.enqueue(status(429, """{"error":{"message":"slow down"}}"""))
        b.enqueue(status(500, """{"error":"upstream is down"}"""))
        c.enqueue(status(402, """{"error":"no credit"}"""))
        d.enqueue(reply("the fourth door answered"))

        val providers = chain(route("one", a), route("two", b), route("three", c), route("four", d))
        val response = providers.step(work, emptyList())

        assertEquals("the fourth door answered", (response as Llm.LlmResponse.Text).content)
        assertEquals("four · m-four", providers.answeredBy)
        assertEquals("every door was asked once", 1, a.requestCount)

        // The work survived: the fourth door received all four messages, in
        // order, including the tool call and its result — not a fresh prompt.
        val sent = d.takeRequest().body.readUtf8()
        assertTrue("the system turn must survive: $sent", sent.contains("You are Vorv."))
        assertTrue("the user turn must survive: $sent", sent.contains("Fix the failing test in ReadmeTest"))
        assertTrue("the tool call must survive: $sent", sent.contains("call-1"))
        assertTrue("the tool result must survive: $sent", sent.contains("class ReadmeTest"))
    }

    // ---- A daily-used-up door must rest, not be hammered on the next step.

    @Test
    fun `a provider whose daily quota is used up is not tried again until its rest ends`() = runBlocking {
        var now = 1_700_000_000_000L
        val router = ProviderRouter(clock = { now })
        val providers = chain(
            route("daily", a),
            route("working", b),
            router = router,
        )

        a.enqueue(status(429, """{"error":{"message":"quota exceeded: requests per day used up"}}"""))
        b.enqueue(reply("step one"))
        providers.step(work, emptyList())

        // Its rest is long (a day is not a minute), so the next step must not
        // knock on that door at all.
        now += 60_000L
        b.enqueue(status(503))
        try {
            providers.step(work, emptyList())
            fail("the one healthy provider failed, so the step must fail")
        } catch (e: Exception) {
            val text = e.message ?: ""
            assertTrue("the sentence must say they are resting: $text", text.contains("rest", ignoreCase = true))
        }
        assertEquals("a used-up daily door must not be hammered", 1, a.requestCount)
    }

    // ---- A door with no key is skipped, never called and failed.

    @Test
    fun `a provider without a key is skipped, not tried and failed`() = runBlocking {
        a.enqueue(status(401, """{"error":"invalid api key"}"""))
        var calls = 0

        // A counting engine, not a real CloudLlm: CloudLlm refuses a blank key
        // by itself, so it would hide whether the CHAIN skipped the door.
        val providers = ProviderChainLlm(
            routes = listOf(route("nokey", a).copy(apiKey = "")),
            engineFor = {
                object : Llm {
                    override val label: String get() = "keyless stand-in"
                    override suspend fun step(
                        messages: List<Llm.Message>,
                        tools: List<Llm.ToolSpec>,
                    ): Llm.LlmResponse {
                        calls++
                        return Llm.LlmResponse.Text("answered without a key", done = true)
                    }
                }
            },
        )
        try {
            providers.step(work, emptyList())
            fail("with no keyed provider nothing may be sent")
        } catch (e: Exception) {
            assertTrue(
                "the sentence must name the missing key: ${e.message}",
                (e.message ?: "").contains("key"),
            )
        }
        assertEquals("a door with no key is never called", 0, calls)
        assertEquals("no request may leave without a key", 0, a.requestCount)
    }

    // ---- A door that does not answer in time is a detour, not a dead task.

    @Test
    fun `a provider that does not answer in time is left behind, and the next answers`() = runBlocking {
        b.enqueue(reply("the second door answered"))

        val providers = chain(route("slow", a), route("working", b))
        val response = providers.step(work, emptyList())

        assertEquals("the second door answered", (response as Llm.LlmResponse.Text).content)
        assertEquals("working · m-working", providers.answeredBy)
        assertTrue(
            "the reason must be kept: ${providers.lastFailure}",
            (providers.lastFailure ?: "").contains("in time"),
        )
    }
}
