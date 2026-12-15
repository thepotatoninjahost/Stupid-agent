package host.vorv.llm

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Cloud reply faults:
 *  - a reply whose text is only in `reasoning` is not empty;
 *  - an empty reply cut by `finish_reason=length` names the real reply limit;
 *  - the shared OkHttp read timeout is longer than the request budget, so the
 *    budget is what decides when a call ends.
 */
class CloudReplyFaultTest {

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

    private fun llm(
        replyTokens: Int = CloudLlm.MAX_OUTPUT_TOKENS,
        attempts: Int = 1,
    ) = CloudLlm(
        apiKey = "k",
        baseUrl = server.url("/v4").toString().trimEnd('/'),
        modelName = "reasoning-model",
        client = OkHttpClient(),
        maxAttempts = attempts,
        backoffMs = 0L,
        replyTokens = replyTokens,
    )

    private val messages = listOf(Llm.Message("user", "hi"))

    @Test
    fun `a reasoning-only reply is used as text instead of counted empty`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"choices":[{"message":{"role":"assistant","content":"","reasoning":"Use the shell tool now."},"finish_reason":"stop"}]}""",
            ),
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"choices":[{"message":{"role":"assistant","reasoning_content":"The answer is 42."},"finish_reason":"stop"}]}""",
            ),
        )

        val first = llm().step(messages, emptyList())
        assertTrue("expected text, got $first", first is Llm.LlmResponse.Text)
        assertEquals("Use the shell tool now.", (first as Llm.LlmResponse.Text).content)
        assertTrue(first.done)

        val second = llm().step(messages, emptyList())
        assertTrue("expected text, got $second", second is Llm.LlmResponse.Text)
        assertEquals("The answer is 42.", (second as Llm.LlmResponse.Text).content)
    }

    @Test
    fun `a length-cut empty reply names the true reply limit`() = runBlocking {
        val body = """{"choices":[{"message":{"role":"assistant","content":""},"finish_reason":"length"}]}"""
        server.enqueue(MockResponse().setResponseCode(200).setBody(body))
        val big = runCatching { llm(replyTokens = 8_192).step(messages, emptyList()) }.exceptionOrNull()
        val bigMessage = big?.message.orEmpty()
        assertTrue("expected the real 8192 limit: $bigMessage", bigMessage.contains("8192-token output ceiling"))
        assertFalse("the old hard-coded 2048 limit must not appear: $bigMessage", bigMessage.contains("2048-token"))

        server.enqueue(MockResponse().setResponseCode(200).setBody(body))
        val small = runCatching { llm(replyTokens = 2_048).step(messages, emptyList()) }.exceptionOrNull()
        val smallMessage = small?.message.orEmpty()
        assertTrue("expected the real 2048 limit: $smallMessage", smallMessage.contains("2048-token output ceiling"))
        assertEquals("the route reports its true limit", 8_192, llm().maxOutputTokens)
        assertEquals("the small route reports its true limit", 2_048, llm(replyTokens = 2_048).maxOutputTokens)
    }

    @Test
    fun `the shared HTTP client read timeout is longer than the request budget`() {
        val client = sharedClient()
        assertTrue(
            "read timeout ${client.readTimeoutMillis} ms must be longer than the " +
                "${CloudLlm.REQUEST_BUDGET_MS} ms request budget",
            client.readTimeoutMillis > CloudLlm.REQUEST_BUDGET_MS,
        )
    }

    /**
     * The production client is private. Kotlin stores a companion val on the
     * enclosing class in some versions and on the Companion object in others,
     * so check both without changing production visibility.
     */
    private fun sharedClient(): OkHttpClient {
        val outer = runCatching { CloudLlm::class.java.getDeclaredField("client") }.getOrNull()
        if (outer != null) {
            outer.isAccessible = true
            return outer.get(null) as OkHttpClient
        }
        val companionField = CloudLlm::class.java.getDeclaredField("Companion")
        companionField.isAccessible = true
        val companion = companionField.get(null)!!
        val field = companion.javaClass.getDeclaredField("client")
        field.isAccessible = true
        return field.get(companion) as OkHttpClient
    }
}
