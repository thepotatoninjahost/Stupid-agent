package host.vorv.llm

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * 0.9.48 STOP fault: GenieX's generateStreamFlow runs a blocking native
 * generate() inside callbackFlow. Cancelling the coroutine alone did not stop
 * the tokens; the local engine must call the SDK's stopStream() when its job
 * enters cancellation. This pins the cancellation hook the local engine uses.
 */
class LocalLlmStopTest {

    @Test
    fun `cancelling a local generation invokes the native stop`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val job = launch {
            withNativeStopOnCancel(stop = { stopped.complete(Unit) }) {
                started.complete(Unit)
                awaitCancellation()
            }
        }
        started.await()
        job.cancelAndJoin()
        withTimeout(2_000) { stopped.await() }
    }

    @Test
    fun `a normal local generation does not call stop`() = runBlocking {
        var stopped = false
        val answer = withNativeStopOnCancel(stop = { stopped = true }) { 42 }
        assertEquals(42, answer)
        assertFalse("stop must not be sent for a generation that finished normally", stopped)
    }
}
