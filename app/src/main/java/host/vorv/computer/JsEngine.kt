package host.vorv.computer

import org.mozilla.javascript.ClassShutter
import org.mozilla.javascript.Context
import org.mozilla.javascript.ContextFactory
import org.mozilla.javascript.EvaluatorException
import org.mozilla.javascript.ScriptableObject

/**
 * The JavaScript half of the app's computer: a real interpreter that runs
 * inside the APK, with no Termux, no shell and no way to reach the phone.
 *
 * The engine exists so the agent can *build and run things* on the device:
 * a computation, a scripted transformation, a small program it wrote itself.
 * It is not a route to Java: every class is refused by [Shutter], including
 * `java.lang.System`, so the only surface a script sees is the standard
 * ECMAScript library plus [console].
 */
class JsEngine(
    private val maxOutput: Int = 8_000,
    /** The clock the deadline is built from; a test pins it to prove the arithmetic. */
    private val now: () -> Long = System::currentTimeMillis,
) : Engine {

    /**
     * The absolute deadline this engine will enforce for a caller's budget.
     *
     * A-260: the test for "the caller's budget is the budget" used a stopwatch
     * (<900 ms) and failed on a busy machine. The defect it guarded against
     * was a 1 s floor (finding 17), so the test now checks this arithmetic on
     * a pinned clock instead, where no scheduling delay can change the result.
     */
    internal fun deadlineFor(timeoutMs: Long): Long = now() + timeoutMs.coerceAtLeast(1L)

    override val id: String = "js"

    /**
     * A worker that outlived its deadline in a call the observer cannot reach.
     * Rhino can stop between script instructions, not inside a native call, so
     * the thread cannot be killed from here. One slot, so a caller that keeps
     * asking cannot leave a new abandoned thread behind on every request; the
     * engine refuses until the stuck worker exits (finding 16).
     */
    @Volatile
    private var stuckWorker: Thread? = null

    override fun available(): Boolean = true

    override fun run(code: String, timeoutMs: Long): EngineRun {
        val lines = java.util.Collections.synchronizedList(mutableListOf<String>())
        val chars = java.util.concurrent.atomic.AtomicInteger(0)
        val console = Console { line ->
            val used = chars.get()
            if (lines.size < MAX_LINES && used < maxOutput) {
                // Cut the line to the room that is left, so the cap is a cap
                // even for one very long line (finding 18).
                val text = line.take((maxOutput - used - 1).coerceAtLeast(0))
                if (text.isNotEmpty()) {
                    chars.addAndGet(text.length + 1)
                    lines += text
                }
            }
        }
        // The caller's budget is the budget: the old floor of 1_000 ms
        // silently ran a 100 ms request for ten times as long (finding 17).
        val limit = timeoutMs.coerceAtLeast(1L)
        val factory = DeadlineFactory(deadlineFor(timeoutMs))

        val worker = Thread {
            var cx: Context? = null
            try {
                cx = factory.enterContext()
                cx.setInterpretedMode(true) // no JIT: predictable deadline checks
                cx.languageVersion = Context.VERSION_ES6
                cx.setClassShutter(Shutter)
                cx.wrapFactory?.isJavaPrimitiveWrap = false

                val scope = cx.initSafeStandardObjects(null, true)
                ScriptableObject.putProperty(scope, "console", Context.javaToJS(console, scope))
                cx.evaluateString(scope, code, "task.js", 1, null)
            } catch (e: EvaluatorException) {
                // A failed script must say why: an empty result the caller
                // cannot explain is the same defect as swallowing the error.
                append(lines, factory.expired, e.details() ?: e.message ?: "evaluation error")
            } catch (e: Throwable) {
                append(lines, factory.expired, e.message ?: e.javaClass.simpleName)
            } finally {
                cx?.let { Context.exit() }
            }
        }.apply {
            isDaemon = true
            name = "vorv-js"
        }

        val previous = stuckWorker
        if (previous != null) {
            if (previous.isAlive) {
                return EngineRun(
                    emptyList(),
                    timedOut = false,
                    error = "the previous script is still stuck in a call that cannot be interrupted",
                )
            }
            stuckWorker = null
        }

        worker.start()
        // Always wait past the script deadline, so a deadline that does fire
        // ends the interpreter before this returns instead of racing the join.
        worker.join(limit + 500)
        val snapshot = synchronized(lines) { lines.toList() }
        if (worker.isAlive) {
            // The deadline fired but the thread has not returned: it is stuck
            // in a call the instruction observer cannot reach (a long native
            // call), not in a script loop — those end at the deadline now.
            // Interrupt so a call that does respond stops, and keep the one
            // thread rather than spawning another abandoned one per request.
            worker.interrupt()
            stuckWorker = worker
            return EngineRun(snapshot, timedOut = true, error = null)
        }
        return EngineRun(snapshot, timedOut = factory.expired, error = null)
    }

    /** Keeps the reason visible without ever growing past the cap. */
    private fun append(lines: MutableList<String>, timedOut: Boolean, message: String) {
        if (!timedOut && lines.size < MAX_LINES) lines += message
    }

    /**
     * Absolute deadline checked by Rhino between instruction batches.
     *
     * Rhino calls [observeInstructionCount] only when the context's instruction
     * threshold is non-zero — `Context` javadoc: "When the threshold is zero,
     * instruction counting is disabled" — and the default is zero. The old
     * factory overrode the observer but never armed it, so the deadline could
     * never fire and every timeout was really "abandon the thread". The
     * threshold is set where the official `ContextFactory` example sets it, in
     * an overridden `makeContext()`.
     */
    private class DeadlineFactory(private val deadline: Long) : ContextFactory() {
        @Volatile var expired: Boolean = false

        override fun makeContext(): Context {
            val cx = super.makeContext()
            cx.optimizationLevel = -1
            cx.instructionObserverThreshold = INSTRUCTIONS_PER_CHECK
            return cx
        }

        override fun observeInstructionCount(cx: Context, instructionCount: Int) {
            if (System.currentTimeMillis() > deadline) {
                expired = true
                // An Error, not an EvaluatorException. The ContextFactory
                // javadoc: "Throw Error instance to ensure that script will
                // never get control back through catch or finally." A script
                // cannot catch its way out of its own deadline.
                throw Error("execution deadline exceeded")
            }
        }
    }

    /**
     * Denies every Java class. The console bridge is a lambda-free object
     * reached through a NativeJavaObject, so its one type must be visible;
     * everything else — including arrays and `Class.forName` results — is
     * refused.
     */
    private object Shutter : ClassShutter {
        override fun visibleToScripts(fullClassName: String): Boolean =
            fullClassName == Console::class.java.name ||
                fullClassName == "java.lang.String"
    }

    /** Plain class: Rhino exposes its methods as script-callable properties. */
    class Console(private val sink: (String) -> Unit) {
        fun log(msg: Any?) = sink(render(msg))
        fun info(msg: Any?) = sink(render(msg))
        fun warn(msg: Any?) = sink("warn: " + render(msg))
        fun error(msg: Any?) = sink("error: " + render(msg))

        private fun render(v: Any?): String = when (v) {
            null -> "null"
            is String -> v
            else -> Context.toString(v)
        }
    }

    private companion object {
        const val MAX_LINES = 2_000
    }
}

/** Instructions between deadline checks; also used by the tool sandbox. */
private const val INSTRUCTIONS_PER_CHECK = 10_000
