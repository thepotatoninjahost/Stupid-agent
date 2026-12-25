package host.vorv.llm

import com.google.gson.JsonObject
import com.google.gson.JsonParser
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
 * NVIDIA's own model page says requests that carry tools for Nemotron 3 Ultra
 * must set chat_template_kwargs: enable_thinking=true and
 * force_nonempty_content=true, or tool calls and reasoning are not parsed
 * correctly. Without it a working key can return empty content or no tool call.
 */
class NvidiaToolRequestTest {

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

    private fun llm() = CloudLlm(
        apiKey = "k",
        baseUrl = server.url("/v1").toString().trimEnd('/'),
        modelName = "nvidia/nemotron-3-ultra-550b-a55b",
        client = OkHttpClient(),
        maxAttempts = 1,
        backoffMs = 0L,
    )

    private fun tool() = Llm.ToolSpec(
        name = "prove_tool_use",
        description = "Call this once.",
        parameters = JsonObject().apply { addProperty("type", "object") },
    )

    private fun assertKwargs(bodyText: String) {
        val body = JsonParser.parseString(bodyText).asJsonObject
        val kwargs = body.getAsJsonObject("chat_template_kwargs")
            ?: throw AssertionError("the NVIDIA tool request has no chat_template_kwargs: $bodyText")
        assertTrue(
            "enable_thinking must be true: $bodyText",
            kwargs.get("enable_thinking")?.asBoolean == true,
        )
        assertTrue(
            "force_nonempty_content must be true: $bodyText",
            kwargs.get("force_nonempty_content")?.asBoolean == true,
        )
    }

    @Test
    fun `nemotron tool requests carry the required chat template kwargs`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"choices":[{"message":{"content":"ok"},"finish_reason":"stop"}]}""",
            ),
        )
        llm().step(listOf(Llm.Message("user", "call it")), listOf(tool()))
        assertKwargs(server.takeRequest().body.readUtf8())

        val sse = "data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\n" +
            "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n" +
            "data: [DONE]\n\n"
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sse),
        )
        llm().stepStreaming(listOf(Llm.Message("user", "call it")), listOf(tool())) {}
        assertKwargs(server.takeRequest().body.readUtf8())
    }

    @Test
    fun `a non-NVIDIA model request does not get NVIDIA-only kwargs`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"choices":[{"message":{"content":"ok"},"finish_reason":"stop"}]}""",
            ),
        )
        CloudLlm(
            apiKey = "k",
            baseUrl = server.url("/v1").toString().trimEnd('/'),
            modelName = "qwen/qwen3-coder",
            client = OkHttpClient(),
            maxAttempts = 1,
            backoffMs = 0L,
        ).step(listOf(Llm.Message("user", "call it")), listOf(tool()))
        val body = JsonParser.parseString(server.takeRequest().body.readUtf8()).asJsonObject
        assertEquals(false, body.has("chat_template_kwargs"))
    }
}
