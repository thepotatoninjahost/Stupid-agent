package host.vorv.llm

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/**
 * An HTTP 200 that ends at finish_reason=length before sending any text is an
 * output-limit truncation, not a dead provider. It must be typed so the
 * kernel can nudge and continue instead of stopping the task.
 */
class TruncatedReplyTypeTest {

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

    @Test
    fun `streaming empty reply at finish_reason length throws OutputTruncatedException`() = runBlocking {
        val sse = "data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"thinking\"}}]}\n\n" +
            "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"length\"}]}\n\n" +
            "data: [DONE]\n\n"
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sse),
        )
        try {
            llm().stepStreaming(listOf(Llm.Message("user", "write a long file")), emptyList()) {}
            fail("an empty truncated reply must throw")
        } catch (e: OutputTruncatedException) {
            assertTrue("the message must name the output ceiling: ${e.message}", e.message.orEmpty().contains("output ceiling"))
        }
    }

    @Test
    fun `non-streaming empty reply at finish_reason length throws OutputTruncatedException`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"choices":[{"message":{"role":"assistant","content":null},"finish_reason":"length"}]}""",
            ),
        )
        try {
            llm().step(listOf(Llm.Message("user", "write a long file")), emptyList())
            fail("an empty truncated reply must throw")
        } catch (e: OutputTruncatedException) {
            assertTrue("the message must name the output ceiling: ${e.message}", e.message.orEmpty().contains("output ceiling"))
        }
    }
}
