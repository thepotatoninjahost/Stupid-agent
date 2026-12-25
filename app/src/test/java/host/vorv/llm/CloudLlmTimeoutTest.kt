package host.vorv.llm

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.ServerSocket
import kotlin.concurrent.thread

/**
 * C-2 (code review, 2026-11-20): a model call must not outlive its task.
 * Before this, `execute()` blocked a thread for the full 120 s read timeout,
 * retries multiplied it, and pressing STOP did nothing until the read
 * returned — the user saw a spinner with no error.
 */
class CloudLlmTimeoutTest {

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

    private fun llm(budgetMs: Long) = CloudLlm(
        apiKey = "k",
        baseUrl = server.url("/v4").toString().trimEnd('/'),
        modelName = "test-model",
        client = OkHttpClient(),
        maxAttempts = 2,
        backoffMs = 10L,
        requestBudgetMs = budgetMs,
    )

    private val messages = listOf(Llm.Message("user", "hi"))

    @Test
    fun `a provider that never answers is cut off inside the budget`() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))

        val started = System.currentTimeMillis()
        val failure = runCatching { llm(budgetMs = 400).step(messages, emptyList()) }
        val elapsed = System.currentTimeMillis() - started

        assertTrue("the call should have failed", failure.isFailure)
        assertTrue(
            "the error must say it timed out, got: ${failure.exceptionOrNull()?.message}",
            failure.exceptionOrNull()?.message?.contains("did not answer within") == true,
        )
        assertTrue("the budget was not honoured: took ${elapsed}ms", elapsed < 5_000)
    }

    @Test
    fun `stopping the task cancels a stalled SSE stream at once`() = runBlocking {
        // 0.9.54 real-screen: STOP during a streaming reply waited for the
        // stalled socket (up to 20 s). The old hook fired only when the
        // coroutine completed, which a blocked read never did.
        val sock = ServerSocket(0)
        var release: () -> Unit = {}
        val gate = java.util.concurrent.CountDownLatch(1)
        release = { gate.countDown() }
        val serverThread = thread(isDaemon = true) {
            runCatching {
                sock.accept().use { s ->
                    val reader = s.getInputStream().bufferedReader()
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    val out = s.getOutputStream()
                    out.write(
                        ("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n" +
                            "Transfer-Encoding: chunked\r\n\r\n").toByteArray(),
                    )
                    val event = "data: {\"choices\":[{\"delta\":{\"content\":\"FIRST\"}}]}\n\n"
                    val bytes = event.toByteArray()
                    out.write((Integer.toHexString(bytes.size) + "\r\n").toByteArray())
                    out.write(bytes)
                    out.write("\r\n".toByteArray())
                    out.flush()
                    gate.await(30, java.util.concurrent.TimeUnit.SECONDS)
                }
            }
        }
        val streaming = CloudLlm(
            apiKey = "k",
            baseUrl = "http://127.0.0.1:${sock.localPort}/v1",
            modelName = "m",
            client = OkHttpClient(),
            maxAttempts = 1,
            backoffMs = 0L,
            requestBudgetMs = 60_000,
        )
        var gotFirst = false
        val job = launch(Dispatchers.IO) {
            runCatching {
                streaming.stepStreaming(
                    listOf(Llm.Message("user", "hi")), emptyList(),
                ) { if (it == "FIRST") gotFirst = true }
            }
        }
        var waited = 0L
        while (!gotFirst && waited < 5_000) {
            delay(10)
            waited += 10
        }
        assertTrue("the stream never delivered its first token", gotFirst)
        val started = System.currentTimeMillis()
        job.cancelAndJoin()
        val elapsed = System.currentTimeMillis() - started
        release()
        runCatching { sock.close() }
        assertTrue("STOP waited ${elapsed}ms for the stalled stream", elapsed < 3_000)
    }

    @Test
    fun `stopping the task cancels the in-flight call at once`() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val call = llm(budgetMs = 60_000)

        val job = launch(Dispatchers.IO) { runCatching { call.step(messages, emptyList()) } }
        // Wait until the request is actually open, so cancellation has something
        // to cancel rather than racing the enqueue.
        var waited = 0L
        while (server.requestCount == 0 && waited < 5_000) {
            delay(10)
            waited += 10
        }
        assertTrue("the request never reached the server", server.requestCount > 0)

        val started = System.currentTimeMillis()
        job.cancelAndJoin()
        val elapsed = System.currentTimeMillis() - started

        // A-260: the defect waits for the full 60 s read budget, so 5 s still
        // catches it while a loaded runner can be slow without a false red.
        assertTrue("cancellation waited ${elapsed}ms for the blocked read", elapsed < 5_000)
    }
}
