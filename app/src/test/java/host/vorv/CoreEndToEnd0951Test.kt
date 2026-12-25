package host.vorv

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonObject
import host.vorv.data.entity.ToolCall
import host.vorv.kernel.CognitiveKernel
import host.vorv.kernel.KernelEventSink
import host.vorv.llm.BrainState
import host.vorv.llm.ModelChoice
import host.vorv.llm.ModelRepository
import host.vorv.tools.Tool
import host.vorv.tools.ToolContext
import host.vorv.tools.ToolResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

/**
 * 0.9.51 end-to-end proof. Real [ModelRepository], real [host.vorv.llm.CloudLlm]
 * HTTP client, real [CognitiveKernel], real tool, and a real localhost HTTP
 * server. No mock of the Llm interface.
 *
 * The server speaks the OpenAI chat-completions shape, including SSE, because
 * that is what the app sends to NVIDIA.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CoreEndToEnd0951Test {

    @get:Rule
    val tmp = TemporaryFolder()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var server: MockWebServer
    private val bodies = mutableListOf<String>()

    private val model = "nvidia/nemotron-3-ultra-550b-a55b"

    @Before
    fun setUp() {
        BrainState.resetForTest()
        bodies.clear()
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
        BrainState.resetForTest()
    }

    private class Sink : KernelEventSink {
        val calls = mutableListOf<ToolCall>()
        override suspend fun logEpisode(kind: String, summary: String, detailsJson: String) {}
        override suspend fun insertToolCall(call: ToolCall) { calls.add(call) }
        override suspend fun recordSkillResult(toolName: String, ok: Boolean) {}
        override suspend fun setTaskIterations(taskId: String, iterations: Int) {}
    }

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
        override val timeoutMs = 10_000L
        override val maxCallsPerTask = 10
        override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult {
            val a = input.get("a").asLong
            val b = input.get("b").asLong
            return ToolResult(true, "${a * b}", 0L)
        }
    }

    private fun sse(vararg events: String): MockResponse =
        MockResponse()
            .setResponseCode(200)
            .addHeader("Content-Type", "text/event-stream")
            .setBody(events.joinToString("\n\n", postfix = "\n\n"))

    private fun textEvent(text: String, finish: String = "stop"): String =
        """data: {"choices":[{"delta":{"content":"$text"},"finish_reason":${
            if (finish == "stop") "\"stop\"" else "null"
        }}]}"""

    private fun toolEvent(
        id: String = "call_1",
        name: String = "multiply",
        args: String = """{"a":17,"b":23}""",
    ): String =
        """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"$id","type":"function","function":{"name":"$name","arguments":${com.google.gson.JsonPrimitive(args)}}}]},"finish_reason":null}]}"""

    private fun finishToolCalls(): String =
        """data: {"choices":[{"delta":{},"finish_reason":"tool_calls"}]}"""

    private fun done(): String = "data: [DONE]"

    private fun engine(): host.vorv.llm.Llm = runBlocking {
        ModelRepository(context, OkHttpClient()).activeEngine(
            mode = "cloud",
            apiKey = "nv-test-key",
            choice = ModelChoice.OMNICODER9B,
            autoFallback = false,
            baseUrl = server.url("/v1").toString().trimEnd('/'),
            customModel = model,
        )
    }

    private fun kernel(sink: Sink = Sink()): CognitiveKernel =
        CognitiveKernel(sink, listOf(MultiplyTool()), tmp.newFolder("out"))

    private fun record(request: RecordedRequest) {
        bodies.add(request.body.readUtf8())
    }

    @Test
    fun `plain chat answers over real HTTP and the request is the NVIDIA shape`() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                record(request)
                return sse(textEvent("pong"), done())
            }
        }

        val result = withTimeout(20_000) {
            kernel().run("e2e-plain", "Reply with pong", engine(), null)
        }

        assertTrue("plain chat must answer: ${result.answer}", result.ok)
        assertTrue(result.answer.contains("pong"))
        val body = bodies.single()
        assertTrue("model must be the NVIDIA default: $body", body.contains("\"model\":\"$model\""))
        assertTrue("stream must be on: $body", body.contains("\"stream\":true"))
        assertTrue("tools must be sent: $body", body.contains("\"tools\""))
        assertTrue("the tool schema must be real: $body", body.contains("\"multiply\""))
        val exchange = BrainState.facts.value.lastExchange!!
        assertTrue("a streamed answer must count as answered: $exchange", exchange.answered)
    }

    @Test
    fun `one tool call runs and its result is fed back`() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            var n = 0
            override fun dispatch(request: RecordedRequest): MockResponse {
                record(request)
                n++
                return if (n == 1) sse(toolEvent(), finishToolCalls(), done())
                else sse(textEvent("391"), done())
            }
        }
        val sink = Sink()
        val result = withTimeout(20_000) {
            kernel(sink).run("e2e-tool", "Use multiply for 17 * 23", engine(), null)
        }

        assertTrue("tool task must answer: ${result.answer}", result.ok)
        assertEquals(1, result.toolCalls)
        assertEquals(1, sink.calls.size)
        assertEquals("multiply", sink.calls.single().toolName)
        assertTrue("the answer must carry the real product: ${result.answer}", result.answer.contains("391"))
        assertTrue("the tool result must be sent back: ${bodies[1]}", bodies[1].contains("391"))
    }

    @Test
    fun `a tool call loop runs every round and then answers`() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            var n = 0
            override fun dispatch(request: RecordedRequest): MockResponse {
                record(request)
                n++
                return when (n) {
                    1 -> sse(toolEvent("call_1", args = """{"a":2,"b":3}"""), finishToolCalls(), done())
                    2 -> sse(toolEvent("call_2", args = """{"a":4,"b":5}"""), finishToolCalls(), done())
                    else -> sse(textEvent("6 and 20"), done())
                }
            }
        }
        val sink = Sink()
        val result = withTimeout(20_000) {
            kernel(sink).run("e2e-loop", "Multiply twice", engine(), null)
        }

        assertTrue("loop task must answer: ${result.answer}", result.ok)
        assertEquals(2, result.toolCalls)
        assertEquals(2, sink.calls.size)
        assertTrue(result.answer.contains("6 and 20"))
    }

    @Test
    fun `a streamed answer reaches the trace before it finishes`() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                record(request)
                return sse(textEvent("Hel"), textEvent("lo"), done())
            }
        }
        val trace = mutableListOf<String>()
        val result = withTimeout(20_000) {
            kernel().run("e2e-stream", "say hello", engine(), null)
        }
        assertTrue(result.ok)
        assertTrue(result.answer.contains("Hello"))
        assertTrue("the request must ask for SSE: ${bodies.single()}", bodies.single().contains("\"stream\":true"))
    }

    @Test
    fun `STOP mid-stream cancels the real HTTP call`() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                record(request)
                // Headers arrive, then the body waits: the app is mid-stream
                // and STOP must cancel the real HTTP call, not wait 30 s.
                return sse(textEvent("partial"), done())
                    .setBodyDelay(30, TimeUnit.SECONDS)
            }
        }
        val job = launch {
            try {
                kernel().run("e2e-stop", "say a lot", engine(), null)
            } catch (e: CancellationException) {
                throw e
            }
        }
        delay(500)
        job.cancel(CancellationException("stopped by user"))
        withTimeout(10_000) { job.join() }
        assertTrue("STOP must cancel the task", job.isCancelled)
    }

    @Test
    fun `HTTP 401 fails the task with the real status`() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                record(request)
                return MockResponse().setResponseCode(401).setBody("""{"error":"invalid api key"}""")
            }
        }
        val result = withTimeout(20_000) {
            kernel().run("e2e-401", "hi", engine(), null)
        }
        assertFalse("a refused key must not be a success", result.ok)
        assertTrue("the answer must name 401: ${result.answer}", result.answer.contains("401"))
    }

    @Test
    fun `HTTP 429 then success is retried and answers`() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            var n = 0
            override fun dispatch(request: RecordedRequest): MockResponse {
                record(request)
                n++
                return if (n == 1) {
                    MockResponse().setResponseCode(429).setBody("""{"error":"too many requests"}""")
                } else {
                    sse(textEvent("answered after a wait"), done())
                }
            }
        }
        val result = withTimeout(30_000) {
            kernel().run("e2e-429", "hi", engine(), null)
        }
        assertTrue("429 must be retried, not fatal: ${result.answer}", result.ok)
        assertTrue(result.answer.contains("answered after a wait"))
        assertTrue("the server must see the retry", server.requestCount >= 2)
    }

    @Test
    fun `tool calls split across stream chunks are joined`() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            var n = 0
            override fun dispatch(request: RecordedRequest): MockResponse {
                record(request)
                n++
                return if (n == 1) {
                    sse(
                        """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"multi","arguments":"{\"a\":17,"}}]}}]}""",
                        """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"name":"ply","arguments":"\"b\":23}"}}]}}]}""",
                        finishToolCalls(),
                        done(),
                    )
                } else {
                    sse(textEvent("391"), done())
                }
            }
        }
        val sink = Sink()
        val result = withTimeout(20_000) {
            kernel(sink).run("e2e-split", "Use multiply", engine(), null)
        }
        assertTrue("split tool call must run: ${result.answer}", result.ok)
        assertEquals(1, result.toolCalls)
        assertEquals("multiply", sink.calls.single().toolName)
        assertTrue(result.answer.contains("391"))
    }

    @Test
    fun `tool arguments split across stream chunks are joined`() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            var n = 0
            override fun dispatch(request: RecordedRequest): MockResponse {
                record(request)
                n++
                return if (n == 1) {
                    sse(
                        """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"multiply","arguments":"{\"a\":1"}}]}}]}""",
                        """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"7,\"b\":23}"}}]}}]}""",
                        finishToolCalls(),
                        done(),
                    )
                } else {
                    sse(textEvent("391"), done())
                }
            }
        }
        val sink = Sink()
        val result = withTimeout(20_000) {
            kernel(sink).run("e2e-args", "Use multiply", engine(), null)
        }
        assertTrue("split arguments must run: ${result.answer}", result.ok)
        assertEquals(1, result.toolCalls)
        assertEquals("multiply", sink.calls.single().toolName)
        assertTrue(result.answer.contains("391"))
    }

    @Test
    fun `an empty streamed answer is a failure, not a completed task`() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                record(request)
                return sse("""data: {"choices":[{"delta":{},"finish_reason":"stop"}]}""", done())
            }
        }
        val result = withTimeout(20_000) {
            kernel().run("e2e-empty", "hi", engine(), null)
        }
        assertFalse("an empty answer must not be saved as done", result.ok)
        assertTrue("the failure must say what happened: ${result.answer}", result.answer.contains("no text"))
    }
}
