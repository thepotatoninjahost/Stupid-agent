package host.vorv.util

import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 0.9.92: the STOP crash.
 *
 * The callbacks that feed these continuations run on their own threads (a
 * WebView callback, an OkHttp callback). A STOP cancels the coroutine while
 * the callback is still in flight, so the callback can land on a
 * continuation that is already finished. The coroutines library documents
 * that "Concurrent invocations of resume methods lead to a
 * IllegalStateException and are considered a programmatic error"
 * (kotlinlang.org, CancellableContinuation API docs) and raises it from
 * `alreadyResumedError("Already resumed, but proposed with update ...")`.
 * On a callback thread nobody catches that, so the process dies — the
 * "Something went wrong with Vorv" screen after STOP.
 *
 * The fix is [resumeOnce], which uses the library's own atomic
 * tryResume/completeResume pair: a late or duplicate callback is dropped
 * instead of crashing the process.
 *
 * Measured behaviour of kotlinx-coroutines 1.11.0 (see the probe in
 * WORKLOG.md): a FIRST plain resume on an already-cancelled continuation is
 * absorbed silently; a SECOND completion throws IllegalStateException. So the
 * fatal path is the double completion, and that is what the old code did
 * whenever two callbacks raced — every one of the four call sites now uses
 * the one-shot helper.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class SafeResumeTest {

    /**
     * THE OLD BEHAVIOUR, KEPT AS EVIDENCE.
     *
     * The old code called `cont.resume(value)` from a callback with no
     * one-shot guard. Two callbacks racing on the same continuation produce
     * the IllegalStateException that killed the app.
     */
    @Test
    fun `the old plain resume throws when a callback arrives twice`() = runBlocking {
        val captured = CompletableDeferred<CancellableContinuation<String>>()
        val job = launch {
            try {
                suspendCancellableCoroutine<String> { cont -> captured.complete(cont) }
            } catch (e: CancellationException) {
                // expected
            }
        }
        val cont = captured.await()

        val first = runCatching { cont.resumeWith(Result.success("first")) }.exceptionOrNull()
        val second = runCatching { cont.resumeWith(Result.success("second")) }.exceptionOrNull()
        job.join()

        assertNull("the first completion is fine", first)
        assertTrue(
            "the second completion must throw (that was the crash); got $second",
            second is IllegalStateException,
        )
    }

    /**
     * Also evidence, stated honestly: a single plain resume on a cancelled
     * continuation is absorbed by the library in 1.11.0 and does NOT throw.
     * That is why the crash needs a second completion, and why a lone
     * `if (cont.isActive)` guard is a check-then-act race.
     */
    @Test
    fun `a single plain resume after cancellation is absorbed, not thrown`() = runBlocking {
        val captured = CompletableDeferred<CancellableContinuation<String>>()
        val job = launch {
            try {
                suspendCancellableCoroutine<String> { cont -> captured.complete(cont) }
            } catch (e: CancellationException) {
                // expected
            }
        }
        val cont = captured.await()
        job.cancelAndJoin()

        val thrown = runCatching { cont.resumeWith(Result.success("late answer")) }.exceptionOrNull()
        assertNull("kotlinx.coroutines 1.11.0 absorbs the first late resume; got $thrown", thrown)
    }

    /** The fix: the same late callback is dropped, and nothing is thrown. */
    @Test
    fun `resumeOnce drops a late callback after cancellation`() = runBlocking {
        val captured = CompletableDeferred<CancellableContinuation<String>>()
        val job = launch {
            try {
                suspendCancellableCoroutine<String> { cont -> captured.complete(cont) }
            } catch (e: CancellationException) {
                // expected
            }
        }
        val cont = captured.await()
        job.cancelAndJoin()

        val handedOver = cont.resumeOnce("late answer")
        assertFalse("a cancelled continuation must not take the value", handedOver)
    }

    /** The normal path still works — the value is delivered to the caller. */
    @Test
    fun `resumeOnce delivers the value when the continuation is live`() = runBlocking {
        val captured = CompletableDeferred<CancellableContinuation<String>>()
        val answer = CompletableDeferred<String>()
        val job = launch {
            try {
                answer.complete(
                    suspendCancellableCoroutine<String> { cont -> captured.complete(cont) },
                )
            } catch (e: CancellationException) {
                // expected
            }
        }
        val cont = captured.await()
        val handedOver = cont.resumeOnce("the answer")
        assertTrue("a live continuation must take the value", handedOver)
        job.join()
        assertEquals("the answer", answer.getCompleted())
    }

    /**
     * Only one of two racing callbacks wins; the loser is dropped, not fatal.
     * This is the exact regression: on the old plain `resume` the second call
     * throws IllegalStateException (see the first test).
     */
    @Test
    fun `only the first of two racing callbacks wins`() = runBlocking {
        val captured = CompletableDeferred<CancellableContinuation<String>>()
        val job = launch {
            try {
                suspendCancellableCoroutine<String> { cont -> captured.complete(cont) }
            } catch (e: CancellationException) {
                // expected
            }
        }
        val cont = captured.await()
        assertTrue(cont.resumeOnce("first"))
        assertFalse("the second callback must be dropped", cont.resumeOnce("second"))
        job.join()
    }

    /** The failure twin behaves the same way. */
    @Test
    fun `resumeOnceWithFailure drops a late failure after cancellation`() = runBlocking {
        val captured = CompletableDeferred<CancellableContinuation<String>>()
        val job = launch {
            try {
                suspendCancellableCoroutine<String> { cont -> captured.complete(cont) }
            } catch (e: CancellationException) {
                // expected
            }
        }
        val cont = captured.await()
        job.cancelAndJoin()

        assertFalse(
            "a cancelled continuation must not take the failure",
            cont.resumeOnceWithFailure(IllegalStateException("too late")),
        )
    }

    /** A live continuation takes the failure and the caller sees it. */
    @Test
    fun `resumeOnceWithFailure delivers the failure to a live caller`() = runBlocking {
        val captured = CompletableDeferred<CancellableContinuation<String>>()
        val answer = CompletableDeferred<Result<String>>()
        val job = launch {
            try {
                answer.complete(
                    runCatching {
                        suspendCancellableCoroutine<String> { cont -> captured.complete(cont) }
                    },
                )
            } catch (e: CancellationException) {
                // expected
            }
        }
        val cont = captured.await()
        assertTrue(cont.resumeOnceWithFailure(IllegalStateException("boom")))
        job.join()
        val result = answer.getCompleted()
        assertTrue("the caller must see the failure", result.isFailure)
        assertTrue(
            "the failure must be the one we raised",
            result.exceptionOrNull() is IllegalStateException,
        )
    }

    /**
     * A resource (an OkHttp Response) that cannot be handed over must still be
     * released, and released exactly once.
     */
    @Test
    fun `a value that cannot be delivered is released exactly once`() = runBlocking {
        val captured = CompletableDeferred<CancellableContinuation<Resource>>()
        val job = launch {
            try {
                suspendCancellableCoroutine<Resource> { cont -> captured.complete(cont) }
            } catch (e: CancellationException) {
                // expected
            }
        }
        val cont = captured.await()
        job.cancelAndJoin()

        val resource = Resource()
        val handedOver = cont.resumeOnce(resource) { r -> r.closed++ }
        assertFalse(handedOver)
        assertEquals("the dropped resource must be released once", 1, resource.closed)
    }

    /** A resource that IS handed over is not released by the helper. */
    @Test
    fun `a value that is handed over is not released`() = runBlocking {
        val captured = CompletableDeferred<CancellableContinuation<Resource>>()
        val job = launch {
            try {
                suspendCancellableCoroutine<Resource> { cont -> captured.complete(cont) }
            } catch (e: CancellationException) {
                // expected
            }
        }
        val cont = captured.await()
        val resource = Resource()
        assertTrue(cont.resumeOnce(resource) { r -> r.closed++ })
        job.join()
        assertEquals("the owner must have the resource", 0, resource.closed)
    }

    /** A tiny stand-in for a closeable resource such as an OkHttp Response. */
    private class Resource {
        var closed = 0
    }
}
