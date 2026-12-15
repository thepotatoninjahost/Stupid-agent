package host.vorv.llm

import com.google.gson.JsonObject
import host.vorv.data.entity.ToolCall
import host.vorv.kernel.CognitiveKernel
import host.vorv.kernel.KernelEventSink
import host.vorv.tools.Tool
import host.vorv.tools.ToolContext
import host.vorv.tools.ToolResult
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * A-169: the only test that ran the real [CloudLlm] through the real
 * [CognitiveKernel] was gated on a live provider key, so in CI the seam that
 * pairs a cloud tool call with the `role="tool"` result was never exercised.
 * This test scripts the provider with MockWebServer and keeps the kernel real:
 * the model asks for `multiply`, the kernel runs it, and the second request must
 * carry the tool result before the final answer is accepted.
 *
 * It does not prove what a live provider does; it proves the app's two halves
 * agree on the message shapes without a key.
 */
class CloudLlmKernelSeamTest {

    @get:Rule
    val tmp = TemporaryFolder()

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

    private fun engine() = CloudLlm(
        apiKey = "k",
        baseUrl = server.url("/v1").toString().trimEnd('/'),
        modelName = "qwen/qwen3-coder",
        client = OkHttpClient(),
        maxAttempts = 1,
        backoffMs = 0L,
    )

    private fun reply(content: String): String =
        """{"choices":[{"message":{"role":"assistant","content":${
            com.google.gson.JsonPrimitive(content)
        }},"finish_reason":"stop"}]}"""

    private class MultiplyTool : Tool {
        override val name = "multiply"
        override val description = "Multiply two integers and return the product."
        override fun schema(): JsonObject = JsonObject().apply {
            addProperty("type", "object")
            add("properties", JsonObject().apply {
                add("a", JsonObject().apply { addProperty("type", "integer") })
                add("b", JsonObject().apply { addProperty("type", "integer") })
            })
            add("required", com.google.gson.JsonArray().apply { add("a"); add("b") })
        }
        override val timeoutMs = 30_000L
        override val maxCallsPerTask: Int = 4

        override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult {
            val a = input.get("a").asLong
            val b = input.get("b").asLong
            return ToolResult(true, "${a * b}", 0L)
        }
    }

    private class QuietSink : KernelEventSink {
        override suspend fun logEpisode(kind: String, summary: String, detailsJson: String) = Unit
        override suspend fun insertToolCall(call: ToolCall) = Unit
        override suspend fun recordSkillResult(toolName: String, ok: Boolean) = Unit
        override suspend fun setTaskIterations(taskId: String, iterations: Int) = Unit
    }

    @Test
    fun `a real SSE tool call with malformed arguments is rejected without crashing`() = runBlocking {
        val sse = "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_1\",\"type\":\"function\",\"function\":{\"name\":\"multiply\",\"arguments\":\"{\\\"a\\\":\"}}]}}]}\n\n" +
            "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\n" +
            "data: [DONE]\n\n"
        repeat(8) {
            server.enqueue(
                MockResponse().setResponseCode(200)
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody(sse),
            )
        }

        val chain = host.vorv.llm.provider.ProviderChainLlm(
            routes = listOf(
                host.vorv.llm.provider.ProviderChainLlm.Route(
                    providerId = "custom", label = "Custom · multiply",
                    baseUrl = server.url("/v1").toString().trimEnd('/'),
                    apiKey = "k", modelId = "multiply",
                ),
            ),
            engineFor = { engine() },
        )
        val kernel = CognitiveKernel(QuietSink(), listOf(MultiplyTool()), tmp.newFolder("badargs"))
        val result = kernel.run(
            "seam-badargs",
            "MODE check bad_tool_arguments?",
            chain,
            null,
        )

        org.junit.Assert.assertFalse("must not report success", result.ok)
        assertTrue("must explain that nothing ran: ${result.answer}", result.answer.contains("could not run") || result.answer.contains("stopped"))
    }

    @Test
    fun `a cloud tool call becomes a real tool run and the result goes back`() = runBlocking {
        val call = "<tool_call>\n<function=multiply>\n<parameter=a>\n17\n</parameter>\n" +
            "<parameter=b>\n23\n</parameter>\n</function>\n</tool_call>"
        server.enqueue(MockResponse().setResponseCode(200).setBody(reply(call)))
        server.enqueue(MockResponse().setResponseCode(200).setBody(reply("391")))

        val kernel = CognitiveKernel(QuietSink(), listOf(MultiplyTool()), tmp.newFolder("out"))
        val result = kernel.run(
            "seam-1",
            "Use the multiply tool to compute 17 * 23. Answer with the product only.",
            engine(),
            null,
        )

        assertTrue("the task failed: ${result.answer}", result.ok)
        assertEquals("the tool must actually be called", 1, result.toolCalls)
        assertTrue("the answer must carry the product: ${result.answer}", result.answer.contains("391"))
        assertEquals("one call for the tool, one for the answer", 2, server.requestCount)

        val first = server.takeRequest()
        assertTrue("the first request carries the user turn", first.bodySize > 0)
        val second = server.takeRequest()
        val body = second.body.readUtf8()
        assertTrue("the tool result must go back as a tool message: $body", body.contains("\"role\":\"tool\""))
        assertTrue("the tool's product must be in the tool message: $body", body.contains("391"))
    }
}
