package host.vorv.tools

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit finding 14 (0.9.52): STOP must cancel a running python_exec promptly,
 * and the stopped run must not be reported as a normal completed result.
 */
class PythonStopPromptTest {

    @Test
    fun `stop cancels the python worker join promptly and asks Python to stop`() = runBlocking {
        val worker = Thread {
            try {
                Thread.sleep(10_000)
            } catch (_: InterruptedException) {
                // test cleanup
            }
        }.apply { isDaemon = true; start() }
        var stopCalled = false
        try {
            val job = launch(Dispatchers.Default) {
                joinPythonWorker(worker, timeoutMs = 5_000, onStop = { stopCalled = true })
                // Reaching here with a live worker is a bug in the helper.
                throw AssertionError("join returned normally although the worker was still running")
            }
            delay(150)
            val started = System.nanoTime()
            job.cancelAndJoin()
            val elapsedMs = (System.nanoTime() - started) / 1_000_000

            assertTrue("STOP waited ${elapsedMs}ms for the join timeout; it must stop promptly", elapsedMs < 1_500)
            assertTrue("STOP must ask Python to stop", stopCalled)
            assertTrue("the cancelled job must not complete normally", job.isCancelled)
        } finally {
            worker.interrupt()
        }
    }

    @Test
    fun `stop marks the interpreter runaway when a native call ignores the stop`() = runBlocking {
        // A worker that ignores the stop signal (for example a long C call)
        // stays alive; the tool must not allow a second script in that
        // interpreter after STOP.
        val worker = Thread {
            try {
                Thread.sleep(10_000)
            } catch (_: InterruptedException) {
                // test cleanup
            }
        }.apply { isDaemon = true; start() }
        var stillRunning = false
        try {
            val job = launch(Dispatchers.Default) {
                joinPythonWorker(
                    worker = worker,
                    timeoutMs = 5_000,
                    onStop = {},
                    onStillRunning = { stillRunning = true },
                )
            }
            delay(150)
            job.cancelAndJoin()

            assertTrue("a worker still alive after STOP must poison the interpreter", stillRunning)
        } finally {
            worker.interrupt()
        }
    }
}
