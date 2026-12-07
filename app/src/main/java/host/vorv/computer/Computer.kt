package host.vorv.computer

import java.io.File
import java.io.IOException

/** Result of one engine execution. */
data class EngineRun(
    val output: List<String>,
    val timedOut: Boolean,
    val error: String?,
)

/** A language runtime the app owns. */
interface Engine {
    val id: String
    fun available(): Boolean
    fun run(code: String, timeoutMs: Long): EngineRun
}

/**
 * The app's computer: a private workspace plus the language runtimes it owns,
 * behind one audit-logged entry point.
 *
 * This is the scheduler the rest of the app talks to instead of a shell. It
 * refuses to run anything it cannot execute itself, it never concatenates a
 * command line, and every run leaves a line in `log/audit.log` recording what
 * engine ran, for how long and how it ended — never the code itself.
 */
class Computer(
    private val home: ComputerHome,
    engines: List<Engine>,
    private val quotaBytes: Long = ComputerHome.DEFAULT_QUOTA,
) {

    private val engines: Map<String, Engine> = engines.associateBy { it.id }

    /** Serializes appends and rotation: concurrent runs must not interleave lines. */
    private val auditLock = Any()

    sealed interface Outcome {
        data class Ok(val engine: String, val output: List<String>, val elapsedMs: Long) : Outcome
        data class Failed(val engine: String, val detail: String, val output: List<String>) : Outcome
        data class TimedOut(val engine: String, val output: List<String>, val budgetMs: Long) : Outcome
        data class Refused(val reason: String) : Outcome
    }

    /** Engines that can actually run right now, with the reason for any that cannot. */
    fun engines(): List<Pair<String, Boolean>> = engines.values.map { it.id to it.available() }

    fun run(kind: String, code: String, timeoutMs: Long, estimatedBytes: Long = 0L): Outcome {
        val engine = engines[kind] ?: return refuse("unknown engine '$kind' (have: ${engines.keys.joinToString()})")
        if (!engine.available()) return refuse("engine '$kind' is not available on this device")
        if (code.isBlank()) return refuse("empty program")
        // The check and the promise are one atomic decision: without this,
        // two runs that start together both pass and then both write
        // (code review finding 13).
        if (!home.reserve(estimatedBytes, quotaBytes)) {
            return refuse("workspace full: ${home.usedBytes()} of $quotaBytes bytes used")
        }
        try {
            if (home.provision().isNotEmpty()) return refuse("workspace cannot be created at ${home.root}")

            val started = System.currentTimeMillis()
            // A-105: a crash is an outcome like any other and must reach the
            // common audit tail. Returning from the catch skipped the one line
            // an audit exists to explain.
            val outcome = try {
                val run = engine.run(code, timeoutMs)
                val elapsed = System.currentTimeMillis() - started
                when {
                    run.timedOut -> Outcome.TimedOut(kind, run.output, timeoutMs)
                    run.error != null -> Outcome.Failed(kind, run.error, run.output)
                    else -> Outcome.Ok(kind, run.output, elapsed)
                }
            } catch (e: Exception) {
                Outcome.Failed(kind, "engine crashed: ${e.message ?: e.javaClass.simpleName}", emptyList())
            }
            val elapsed = System.currentTimeMillis() - started
            audit(kind, outcome, elapsed, code.length)
            return outcome
        } finally {
            home.release(estimatedBytes)
        }
    }

    private fun refuse(reason: String): Outcome {
        audit("none", Outcome.Refused(reason), 0L, 0)
        return Outcome.Refused(reason)
    }

    /**
     * Append-only, best-effort: a failed audit write must never fail the task
     * the user asked for, but it is reported as a line the next reader sees.
     */
    private fun audit(engine: String, outcome: Outcome, elapsedMs: Long, codeChars: Int) {
        val verdict = when (outcome) {
            is Outcome.Ok -> "ok"
            is Outcome.Failed -> "failed"
            is Outcome.TimedOut -> "timeout"
            is Outcome.Refused -> "refused"
        }
        val detail = when (outcome) {
            is Outcome.Failed -> outcome.detail.take(200).replace('\n', ' ')
            is Outcome.Refused -> outcome.reason.take(200)
            is Outcome.TimedOut -> "budget ${outcome.budgetMs}ms"
            is Outcome.Ok -> "${outcome.output.size} lines"
        }
        val line = "${System.currentTimeMillis()} engine=$engine verdict=$verdict ms=$elapsedMs " +
            "codeChars=$codeChars $detail\n"
        val log = File(home.logDir, "audit.log")
        synchronized(auditLock) {
            try {
                log.parentFile?.mkdirs()
                if (log.length() + line.length > MAX_AUDIT_BYTES) {
                    val previous = File(home.logDir, "audit.log.1")
                    previous.delete()
                    if (!log.renameTo(previous)) {
                        // Keep the bound even when the rename fails; the line
                        // says the older history was dropped rather than
                        // pretending it is all here.
                        log.writeText(
                            "${System.currentTimeMillis()} audit history dropped at " +
                                "$MAX_AUDIT_BYTES bytes\n",
                        )
                    }
                }
                log.appendText(line)
            } catch (_: IOException) {
                // Never let bookkeeping break execution.
            }
        }
    }

    companion object {
        /**
         * The audit log is capped so it cannot grow without bound inside the
         * same quota it is counting (code review finding 11). One previous
         * file is kept; older history is dropped deliberately.
         */
        const val MAX_AUDIT_BYTES: Long = 64L * 1024
    }
}
