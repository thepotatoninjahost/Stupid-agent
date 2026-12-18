package host.vorv.computer

import org.mozilla.javascript.ClassShutter
import org.mozilla.javascript.Context
import org.mozilla.javascript.ContextFactory
import org.mozilla.javascript.EvaluatorException
import org.mozilla.javascript.ScriptableObject
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/** The raw result of one Rhino evaluation, before any process boundary. */
internal data class JsRawResult(
    val output: List<String>,
    val timedOut: Boolean,
    val error: String?,
)

/**
 * The Rhino interpreter shared by the in-process fallback, the JVM child
 * process and the Android `:js` service process.
 *
 * The instruction observer stops script loops; it cannot stop a thread stuck
 * inside Rhino's Java/native call (for example JSON.stringify over millions of
 * values). The caller therefore has to own a killable process: this object
 * returns after `timeoutMs + 500 ms` with `timedOut = true` when a worker is
 * still alive, and the process boundary ends the stuck thread.
 */
internal object JsRuntime {
    const val MAX_LINES = 2_000
    private const val INSTRUCTIONS_PER_CHECK = 10_000

    fun run(
        code: String,
        timeoutMs: Long,
        maxOutput: Int,
        now: () -> Long = System::currentTimeMillis,
        onLine: ((String) -> Unit)? = null,
    ): JsRawResult {
        val lines = Collections.synchronizedList(mutableListOf<String>())
        val chars = AtomicInteger(0)
        val limit = timeoutMs.coerceAtLeast(1L)
        val factory = DeadlineFactory(now() + limit)
        val console = JsEngine.Console { line ->
            val used = chars.get()
            if (lines.size < MAX_LINES && used < maxOutput) {
                val text = line.take((maxOutput - used - 1).coerceAtLeast(0))
                if (text.isNotEmpty()) {
                    chars.addAndGet(text.length + 1)
                    lines += text
                    host.vorv.tools.Attempt.of("notify JS line listener") { onLine?.invoke(text) }
                }
            }
        }

        val worker = Thread {
            var cx: Context? = null
            try {
                cx = factory.enterContext()
                cx.setInterpretedMode(true)
                cx.languageVersion = Context.VERSION_ES6
                cx.setClassShutter(Shutter)
                cx.wrapFactory?.isJavaPrimitiveWrap = false

                val scope = cx.initSafeStandardObjects(null, true)
                ScriptableObject.putProperty(scope, "console", Context.javaToJS(console, scope))
                cx.evaluateString(scope, code, "task.js", 1, null)
            } catch (e: EvaluatorException) {
                append(lines, factory.expired, e.details() ?: e.message ?: "evaluation error", onLine)
            } catch (e: Throwable) {
                append(lines, factory.expired, e.message ?: e.javaClass.simpleName, onLine)
            } finally {
                cx?.let { Context.exit() }
            }
        }.apply {
            isDaemon = true
            name = "vorv-js"
        }

        worker.start()
        worker.join(limit + 500)
        if (worker.isAlive) {
            worker.interrupt()
            return JsRawResult(synchronized(lines) { lines.toList() }, timedOut = true, error = null)
        }
        return JsRawResult(synchronized(lines) { lines.toList() }, timedOut = factory.expired, error = null)
    }

    private fun append(
        lines: MutableList<String>,
        timedOut: Boolean,
        message: String,
        onLine: ((String) -> Unit)?,
    ) {
        if (!timedOut && lines.size < MAX_LINES) {
            lines += message
            host.vorv.tools.Attempt.of("notify JS line listener") { onLine?.invoke(message) }
        }
    }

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
                throw Error("execution deadline exceeded")
            }
        }
    }

    private object Shutter : ClassShutter {
        override fun visibleToScripts(fullClassName: String): Boolean =
            fullClassName == JsEngine.Console::class.java.name ||
                fullClassName == "java.lang.String"
    }
}
