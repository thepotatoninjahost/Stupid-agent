package host.vorv.tools

/**
 * For the places where a failure is genuinely survivable and the caller wants
 * to carry on: the failure is still written down, once, with what was being
 * attempted. The rule this exists to enforce is the owner's: nothing fails
 * silently.
 *
 * `runCatching { … }` on its own still has its uses (you may want the
 * `Result`), but a `runCatching` whose result is thrown away leaves no trace.
 * [SilentFailureGuardTest] keeps that count from growing.
 */
object Attempt {

    /** Replaced in tests. Never throws: a logger that fails must not mask the failure. */
    @Volatile
    var logger: (String) -> Unit = { message ->
        try {
            android.util.Log.e("VorvAttempt", message)
        } catch (_: Throwable) {
            // Log is stubbed in plain JVM tests; losing a log line is not worth a crash.
        }
    }

    /**
     * Runs [block]; on an ordinary failure logs one line and returns null.
     *
     * A-72: this used to catch Throwable, so a CancellationException from a
     * suspending block was logged and turned into null — a stopped task kept
     * working with an empty result — and OutOfMemoryError was swallowed too.
     * Cancellation propagates; only Exception is survivable.
     */
    inline fun <T> of(what: String, block: () -> T): T? = try {
        block()
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        note(what, e)
        null
    }

    /** As [of], with the value to use when it fails. */
    inline fun <T> orDefault(what: String, fallback: T, block: () -> T): T = of(what, block) ?: fallback

    fun note(what: String, t: Throwable) {
        // A-193: a caller-installed logger may throw; Attempt promises it never
        // does, and losing a log line must not mask the original failure.
        try {
            logger("$what failed — ${t.javaClass.simpleName}: ${t.message ?: "no message"}")
        } catch (_: Throwable) {
            // nothing useful can be reported from inside the reporter
        }
    }
}
