package host.vorv.util

import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.InternalCoroutinesApi

/**
 * One-shot, race-free resume for a cancellable continuation.
 *
 * Why this exists (0.9.92): a callback that arrives AFTER the coroutine was
 * cancelled used to call `cont.resume(value)`. The coroutines library treats a
 * second completion of a continuation as a programmatic error and raises
 * IllegalStateException ("Already resumed, but proposed with update ..."). That
 * throw happens inside a callback thread (a WebView/OkHttp callback) where
 * nobody catches it, so the whole app process dies — the "Something went wrong
 * with Vorv" screen the owner sees after pressing STOP.
 *
 * The documented rules we rely on (kotlinlang.org API docs for
 * CancellableContinuation):
 *  - "CancellableContinuation allows concurrent invocations of the cancel and
 *    resume pair, guaranteeing that only one of these operations will succeed."
 *  - "Concurrent invocations of resume methods lead to a IllegalStateException
 *    and are considered a programmatic error."
 *
 * `tryResume`/`completeResume` are the atomic pair the coroutines library
 * itself uses for exactly this: tryResume returns null when the continuation
 * is already resumed OR cancelled, so the late callback is simply dropped
 * instead of throwing.
 */
@OptIn(InternalCoroutinesApi::class)
fun <T> CancellableContinuation<T>.resumeOnce(value: T): Boolean {
    val token = tryResume(value) ?: return false
    completeResume(token)
    return true
}

/**
 * Resume a value that must be released if it cannot be used (an OkHttp
 * Response, for example).
 *
 * Ownership, stated plainly:
 *  - the value is handed over  -> the caller owns it and must use it;
 *  - the value is dropped here  -> [onCancellation] releases it, exactly once;
 *  - the value is handed over but the coroutine is cancelled before it can use
 *    it -> the library invokes [onCancellation] for us (that is what the
 *    three-argument tryResume is for).
 *
 * [onCancellation] must therefore be idempotent: the library calls it when
 * cancellation beats delivery, and we call it when delivery is impossible.
 */
@OptIn(InternalCoroutinesApi::class)
fun <T> CancellableContinuation<T>.resumeOnce(
    value: T,
    onCancellation: (value: T) -> Unit,
): Boolean {
    val token = tryResume(value, null) { _, v, _ -> onCancellation(v) }
    if (token == null) {
        // The continuation was already cancelled or already completed, so the
        // library never learned about this value and never released it.
        onCancellation(value)
        return false
    }
    completeResume(token)
    return true
}

/**
 * The failure twin of [resumeOnce]: resumes with an exception, or drops it if
 * the continuation was already cancelled or resumed.
 */
@OptIn(InternalCoroutinesApi::class)
fun <T> CancellableContinuation<T>.resumeOnceWithFailure(cause: Throwable): Boolean {
    val token = tryResumeWithException(cause) ?: return false
    completeResume(token)
    return true
}
