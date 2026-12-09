package host.vorv.llm

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The owner's Setup test sent `openrouter/free` and got back HTTP 200 with no
 * text, which read as a dead model. OpenRouter's own docs say a router alias
 * answers with the exact model that served it in the response's `model` field
 * (https://learn.openrouter.ai/courses/first-request/read-the-response).
 *
 * So: ask the same alias once more before judging it, and name the model that
 * answered instead of the alias.
 */
class FreeRouterRetryTest {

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

    private fun baseUrl(): String = server.url("/v1").toString().trimEnd('/')

    private fun reply(model: String, content: String): MockResponse = MockResponse()
        .setHeader("Content-Type", "application/json")
        .setBody(
            "{\"id\":\"gen-1\",\"model\":\"$model\",\"choices\":[{" +
                "\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\",\"content\":\"$content\"}}]}",
        )

    @Test
    fun `the probe retries the free router once and names the model that answered`() = runBlocking {
        server.enqueue(reply("openrouter/free", ""))
        server.enqueue(reply("google/gemma-4-31b-it:free", "VORV_KEY_OK"))

        val probe = CloudLlm.probeAnswerAt(
            "k", baseUrl(), "openrouter/free", client = OkHttpClient(),
        ).getOrThrow()

        assertEquals("VORV_KEY_OK", probe.text)
        assertEquals("google/gemma-4-31b-it:free", probe.answeredModel)
        assertEquals("the empty first reply must be retried exactly once", 2, server.requestCount)
    }

    @Test
    fun `a concrete model with an empty reply is still not retried`() = runBlocking {
        server.enqueue(reply("qwen/qwen3-coder", ""))

        val probe = CloudLlm.probeAnswerAt(
            "k", baseUrl(), "qwen/qwen3-coder", client = OkHttpClient(),
        )

        assertTrue(probe.isFailure)
        assertEquals("only a router alias gets the extra ask", 1, server.requestCount)
    }

    @Test
    fun `a router reply names the routed model in the header label`() = runBlocking {
        server.enqueue(reply("google/gemma-4-31b-it:free", "Hello"))

        val llm = CloudLlm(
            apiKey = "k",
            baseUrl = baseUrl(),
            modelName = "openrouter/free",
            client = OkHttpClient(),
            maxAttempts = 2,
            backoffMs = 0L,
        )
        val response = llm.step(listOf(Llm.Message("user", "hi")), emptyList())

        assertEquals("Hello", (response as Llm.LlmResponse.Text).content)
        assertEquals("google/gemma-4-31b-it:free (cloud)", llm.label)
    }

    @Test
    fun `a task reply from the free router is retried once when it is empty`() = runBlocking {
        server.enqueue(reply("openrouter/free", ""))
        server.enqueue(reply("google/gemma-4-31b-it:free", "Hello"))

        val llm = CloudLlm(
            apiKey = "k",
            baseUrl = baseUrl(),
            modelName = "openrouter/free",
            client = OkHttpClient(),
            maxAttempts = 2,
            backoffMs = 0L,
        )
        val response = llm.step(listOf(Llm.Message("user", "hi")), emptyList())

        assertEquals("Hello", (response as Llm.LlmResponse.Text).content)
        assertEquals(2, server.requestCount)
    }
}
