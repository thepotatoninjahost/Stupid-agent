package host.vorv.kernel

import host.vorv.data.entity.ToolCall
import host.vorv.llm.CloudLlm
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 0.9.49: cloud text reaches the kernel trace while it is generated. */
class Streaming0949Test {

    @get:Rule
    val tmp = TemporaryFolder()

    private class Sink : KernelEventSink {
        override suspend fun logEpisode(kind: String, summary: String, detailsJson: String) {}
        override suspend fun insertToolCall(call: ToolCall) {}
        override suspend fun recordSkillResult(toolName: String, ok: Boolean) {}
        override suspend fun setTaskIterations(taskId: String, iterations: Int) {}
    }

    @Test
    fun `cloud sse chunks stream through the kernel trace and finish the answer`() = runBlocking {
        val server = MockWebServer()
        val bodies = mutableListOf<String>()
        val sse = listOf(
            """data: {"choices":[{"delta":{"content":"Hel"},"finish_reason":null}]}""",
            """data: {"choices":[{"delta":{"content":"lo"},"finish_reason":"stop"}]}""",
            "data: [DONE]",
        ).joinToString("\n\n", postfix = "\n\n")
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                bodies.add(request.body.readUtf8())
                return MockResponse()
                    .setResponseCode(200)
                    .addHeader("Content-Type", "text/event-stream")
                    .setBody(sse)
            }
        }
        server.start()
        try {
            val llm = CloudLlm(
                apiKey = "k",
                baseUrl = server.url("/v1").toString().trimEnd('/'),
                modelName = "test-model",
                client = OkHttpClient(),
                maxAttempts = 1,
                backoffMs = 0L,
            )
            val kernel = CognitiveKernel(Sink(), emptyList(), tmp.newFolder("out"))
            val trace = mutableListOf<TraceStep>()
            val collector = launch(start = CoroutineStart.UNDISPATCHED) {
                kernel.trace.collect { trace.add(it) }
            }
            val result = withTimeout(15_000) {
                kernel.run("t-stream", "say hello", llm, null)
            }
            collector.cancel()

            assertTrue("streamed answer must finish: ${result.answer}", result.ok)
            assertTrue("the complete text must arrive: ${result.answer}", result.answer.contains("Hello"))
            assertTrue("the request must ask the provider to stream", bodies.any { it.contains("\"stream\":true") })
            assertTrue(
                "the UI must receive streaming trace steps while text is generated",
                trace.any { it.javaClass.simpleName == "Streaming" },
            )
        } finally {
            server.shutdown()
        }
    }
}
