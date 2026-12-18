package host.vorv.computer

import org.mozilla.javascript.Context
import java.io.File

/**
 * The JavaScript half of the app's computer: a real interpreter that runs
 * inside the APK, with no Termux, no shell and no way to reach the phone.
 *
 * The engine exists so the agent can *build and run things* on the device:
 * a computation, a scripted transformation, a small program it wrote itself.
 * It is not a route to Java: every class is refused by [JsRuntime]'s shutter,
 * including `java.lang.System`, so the only surface a script sees is the
 * standard ECMAScript library plus [Console].
 *
 * Review #16: Rhino can stop between script instructions but cannot interrupt
 * a thread blocked in a long Java/native call (JSON.stringify over millions of
 * values, for example). Production therefore runs the evaluator in a killable
 * process — the `:js` service on Android, and a child JVM in desktop tests.
 * When the deadline expires the process is killed, ending the stuck thread,
 * and the next call starts a fresh process. No single stuck worker can wedge
 * the engine.
 */
class JsEngine(
    private val maxOutput: Int = 8_000,
    /** The clock the deadline is built from; a test pins it to prove the arithmetic. */
    private val now: () -> Long = System::currentTimeMillis,
    /**
     * The process boundary that runs the script. Null picks the platform's
     * isolated runner: Android production passes [AndroidJsSandbox] from
     * ComputerTool; a desktop JVM (unit tests) uses a child JVM process.
     */
    private val sandbox: JsSandbox? = null,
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

    override fun available(): Boolean = true

    override fun run(code: String, timeoutMs: Long): EngineRun {
        val limit = timeoutMs.coerceAtLeast(1L)
        val runner = sandbox ?: defaultSandbox()
        return runner.run(code, limit, maxOutput)
    }

    /**
     * A desktop JVM can isolate the interpreter with a child process; Android
     * production uses [AndroidJsSandbox] so this fallback only runs where a
     * `java` binary exists. The in-process path is still honest about its
     * limit: it runs the same interpreter and reports a timeout, but cannot
     * kill a thread stuck in a native call.
     */
    private fun defaultSandbox(): JsSandbox {
        val java = javaExecutable()
        return if (java != null) JvmProcessJsSandbox(java) else InProcessJsSandbox(now)
    }

    private fun javaExecutable(): File? {
        val home = System.getProperty("java.home") ?: return null
        val exe = if (File.separatorChar == '\\') "java.exe" else "java"
        val file = File(File(home, "bin"), exe)
        return file.takeIf { it.isFile && it.canExecute() }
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
}

/** One process-isolated execution boundary. */
fun interface JsSandbox {
    fun run(code: String, timeoutMs: Long, maxOutput: Int): EngineRun
}

/**
 * The no-process fallback used only when no killable process exists. It keeps
 * no stuck-worker slot, so a later call still starts; a stuck thread cannot be
 * killed here, which is why Android production does not use this path.
 */
internal class InProcessJsSandbox(
    private val now: () -> Long = System::currentTimeMillis,
) : JsSandbox {
    override fun run(code: String, timeoutMs: Long, maxOutput: Int): EngineRun {
        val result = JsRuntime.run(code, timeoutMs, maxOutput, now)
        return EngineRun(result.output, result.timedOut, result.error)
    }
}
