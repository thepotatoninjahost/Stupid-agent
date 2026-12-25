package host.vorv.llm

import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/** M-1: a completion body is read to a ceiling, and a bad reply names itself. */
class LlmBodyLimitTest {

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

    private fun llm(attempts: Int = 1) = CloudLlm(
        apiKey = "k",
        baseUrl = server.url("/v4").toString().trimEnd('/'),
        modelName = "some-model",
        client = OkHttpClient(),
        maxAttempts = attempts,
        backoffMs = 0L,
    )

    @Test
    fun `readBounded stops at the ceiling and names the byte cap that fired`() {
        val big = "x".repeat(CloudLlm.MAX_RESPONSE_BYTES + 5_000)
        val text = CloudLlm.readBounded(big.toResponseBody("text/plain".toMediaType()))
        assertTrue("the read must be bounded", text.length <= CloudLlm.MAX_RESPONSE_CHARS + 400)
        // #92: the marker used to claim the CHAR cap caused a cut that the
        // BYTE cap actually made. The sentence now names both caps precisely.
        assertTrue(text, text.contains("the read stopped at ${CloudLlm.MAX_RESPONSE_BYTES} bytes"))
        assertTrue(text, text.contains("first ${CloudLlm.MAX_RESPONSE_CHARS} chars"))
    }

    // A-170: the branch is `size >= maxBytes` plus one probe byte, so a body
    // exactly at the ceiling must be untouched and one byte more must be cut.
    @Test
    fun `a body exactly at the byte cap is complete, not truncated`() {
        val body = "x".repeat(CloudLlm.MAX_RESPONSE_BYTES)
        val text = CloudLlm.readBounded(body.toResponseBody("text/plain".toMediaType()))
        assertEquals("a complete body must come back unchanged", body.length, text.length)
        assertTrue("no marker on an exact-cap body", !text.contains("truncated"))
    }

    @Test
    fun `one byte over the cap is marked truncated`() {
        val body = "x".repeat(CloudLlm.MAX_RESPONSE_BYTES + 1)
        val text = CloudLlm.readBounded(body.toResponseBody("text/plain".toMediaType()))
        assertTrue(text, text.contains("truncated"))
        assertTrue(text, text.contains("stopped at ${CloudLlm.MAX_RESPONSE_BYTES} bytes"))
    }

    /** #92: a byte cap below the char cap used to produce NO marker at all. */
    @Test
    fun `a byte cap smaller than the char cap still announces itself`() {
        val body = "q".repeat(100)
        val text = CloudLlm.readBounded(body.toResponseBody("text/plain".toMediaType()), 64)
        assertTrue(text, text.contains("the read stopped at 64 bytes"))
        assertTrue("the body must be cut at 64 bytes", text.startsWith("q".repeat(64)))
        assertTrue("only the marker follows the 64 bytes: ${text.length}", text.length < 64 + 200)
    }

    /**
     * #91: a deterministic malformed 200 (choices is not an array) cannot
     * change on a retry; the old generic catch asked and billed four times.
     */
    @Test
    fun `a non-array choices field is sent once`() = runBlocking {
        repeat(4) { server.enqueue(MockResponse().setResponseCode(200).setBody("""{"choices":"nope"}""")) }
        val thrown = runCatching {
            llm(attempts = 4).step(listOf(Llm.Message("user", "hi")), emptyList())
        }.exceptionOrNull()

        assertTrue("expected a non-retryable refusal, got $thrown", thrown is NonRetryableLlmException)
        assertEquals("a deterministic malformed reply must be requested once", 1, server.requestCount)
    }

    /** #91: a tool_call with no function object is the same deterministic case. */
    @Test
    fun `a tool call without a function is sent once`() = runBlocking {
        val body = """{"choices":[{"message":{"content":"","tool_calls":[{"id":"1"}]},"finish_reason":"stop"}]}"""
        repeat(4) { server.enqueue(MockResponse().setResponseCode(200).setBody(body)) }
        val thrown = runCatching {
            llm(attempts = 4).step(listOf(Llm.Message("user", "hi")), emptyList())
        }.exceptionOrNull()

        assertTrue("expected a non-retryable refusal, got $thrown", thrown is NonRetryableLlmException)
        assertEquals("a malformed tool call must be requested once", 1, server.requestCount)
    }

    @Test
    fun `readBounded leaves a small body exactly as sent`() {
        val small = """{"ok":true}"""
        assertTrue(CloudLlm.readBounded(small.toResponseBody()) == small)
        assertTrue(CloudLlm.readBounded(null).isEmpty())
    }

    @Test
    fun `a ten megabyte reply is cut and reported, never buffered whole`() = runBlocking {
        val prefix = """{"choices":[{"message":{"content":"ok"},"finish_reason":"stop"}],"pad":""""
        val huge = prefix + "\"" + "y".repeat(10_000_000) + "\"}"
        server.enqueue(MockResponse().setResponseCode(200).setBody(huge))

        try {
            llm(attempts = 1).step(listOf(Llm.Message("user", "hi")), emptyList())
            fail("a cut-off completion is not a completion")
        } catch (e: RuntimeException) {
            val message = e.message!!
            assertTrue(message.contains("not a completion object"))
            val read = Regex("""(\d+) chars read""").find(message)?.groupValues?.get(1)?.toInt()
            assertTrue("the read must stop at the ceiling, got: $message", read != null && read < 2_100_000)
        }
    }

    @Test
    fun `a reply just under the ceiling is used unchanged`() = runBlocking {
        val text = "z".repeat(1_500_000)
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"choices":[{"message":{"content":"$text"},"finish_reason":"stop"}]}""",
            ),
        )
        val response = llm().step(listOf(Llm.Message("user", "hi")), emptyList())
        assertTrue((response as Llm.LlmResponse.Text).content == text)
    }

    @Test
    fun `a reply that is not a completion names the real cause`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody("<html>gateway</html>"))
        try {
            llm(attempts = 1).step(listOf(Llm.Message("user", "hi")), emptyList())
            fail("expected a named failure")
        } catch (e: RuntimeException) {
            assertTrue(e.message!!.contains("LLM reply was not a completion object"))
            assertTrue(e.message!!.contains("HTTP 200"))
            assertTrue(e.message!!.contains("chars read"))
            // 0.9.54 real-screen: Gson's help URL and Java exception text
            // leaked into the chat bubble.
            assertTrue("must not leak Gson help URL: ${e.message}", !e.message!!.contains("github.com"))
            assertTrue("must not leak Gson class text: ${e.message}", !e.message!!.contains("JsonSyntaxException"))
        }
    }

    @Test
    fun `a non-streaming tool call cut at the token limit is marked truncated`() = runBlocking {
        // 0.9.54 real-screen: the JSON (non-SSE) path forgot the length flag,
        // so a cut js_exec call was sent to the kernel as a normal tool call.
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":null," +
                    "\"tool_calls\":[{\"id\":\"c1\",\"type\":\"function\",\"function\":" +
                    "{\"name\":\"js_exec\",\"arguments\":\"{\\\"code\\\":\\\"console.log(1\"}}]}," +
                    "\"finish_reason\":\"length\"}]}",
            ),
        )
        val response = llm(attempts = 1).step(
            listOf(Llm.Message("user", "hi")),
            listOf(Llm.ToolSpec("js_exec", "run js", com.google.gson.JsonObject())),
        )
        val tool = response as? Llm.LlmResponse.ToolUse
        assertTrue("expected ToolUse, got $response", tool != null)
        assertTrue("finish_reason=length must mark the call truncated", tool!!.truncated)
    }

    @Test
    fun `a Setup probe 401 is an HTTP failure, not a dead address`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401).setBody("{\"error\":\"bad key\"}"))
        val result = CloudLlm.probeAnswerAt(
            "k", server.url("/v1").toString().trimEnd('/'), "m", client = OkHttpClient(),
        )
        assertTrue(result.isFailure)
        val e = result.exceptionOrNull()
        assertTrue("expected LlmHttpException(401), got ${e?.javaClass?.name}: ${e?.message}", e is LlmHttpException)
        assertEquals(401, (e as LlmHttpException).code)
    }

    @Test
    fun `a mid-stream retry resets the live bubble before the recovered answer`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"FIRST-PART\"}}]}\n\n"),
        )
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                    "data: {\"choices\":[{\"delta\":{\"content\":\"RECOVERED\"}}]}\n\n" +
                        "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n" +
                        "data: [DONE]\n\n",
                ),
        )
        val deltas = ArrayList<String>()
        val response = llm(attempts = 2).stepStreaming(
            listOf(Llm.Message("user", "hi")), emptyList(),
        ) { deltas.add(it) }
        assertEquals("RECOVERED", (response as Llm.LlmResponse.Text).content)
        assertEquals(
            listOf("FIRST-PART", Llm.STREAM_RESET_MARKER, "RECOVERED"),
            deltas,
        )
    }
}
