package host.vorv.llm

import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * The reply ceiling the app asks for. Before this change every cloud request
 * sent `max_tokens: 2048`, so a whole screen file could not fit in one answer.
 * The build path needs 8,192; a route that refuses it can still ask for 2,048.
 */
class LlmReplyCapTest {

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

    private fun answer() {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"choices":[{"message":{"content":"ok"},"finish_reason":"stop"}]}""",
            ),
        )
    }

    private fun sentMaxTokens(): Int {
        val body = server.takeRequest().body.readUtf8()
        return JsonParser.parseString(body).asJsonObject.get("max_tokens").asInt
    }

    @Test
    fun `the default request asks for eight thousand one hundred and ninety two`() = runBlocking {
        answer()
        // An injected client keeps the system DNS, like the other MockWebServer
        // tests; the production default is the guarded one.
        CloudLlm(
            apiKey = "k",
            baseUrl = server.url("/v1").toString().trimEnd('/'),
            modelName = "m",
            client = OkHttpClient(),
        ).step(listOf(Llm.Message("user", "hi")), emptyList())
        assertEquals(8_192, sentMaxTokens())
    }

    @Test
    fun `a route that refuses the big reply can ask for the old cap`() = runBlocking {
        answer()
        CloudLlm(
            apiKey = "k",
            baseUrl = server.url("/v1").toString().trimEnd('/'),
            modelName = "m",
            client = OkHttpClient(),
            replyTokens = 2_048,
        ).step(listOf(Llm.Message("user", "hi")), emptyList())
        assertEquals(2_048, sentMaxTokens())
    }

    @Test
    fun `the constants name both ceilings`() {
        assertEquals(8_192, CloudLlm.MAX_OUTPUT_TOKENS)
        assertEquals(2_048, CloudLlm.SMALL_OUTPUT_TOKENS)
    }
}
