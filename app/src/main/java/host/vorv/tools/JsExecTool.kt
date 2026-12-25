package host.vorv.tools

import com.google.gson.JsonObject
import org.mozilla.javascript.ClassShutter
import org.mozilla.javascript.Context
import org.mozilla.javascript.ContextFactory
import org.mozilla.javascript.EvaluatorException
import org.mozilla.javascript.NativeJavaObject
import org.mozilla.javascript.Scriptable
import org.mozilla.javascript.WrapFactory
import org.mozilla.javascript.lc.type.TypeInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * js_exec — run JavaScript in a HARDENED Rhino sandbox (audit finding C-1 + H-3).
 *
 * Defense in depth, each layer verified by JsExecToolTest (attack cases) and
 * by a local Rhino-jar prototype during remediation:
 *
 *  1. ClassShutter — the ONLY Java classes visible to script are Rhino's own,
 *     a tiny allowlist of immutable java.lang types, and the console bridge's
 *     own class. Every class access through every namespace path
 *     (Packages.java.lang.System, java.lang.Runtime, Class.forName, …) is
 *     denied at the JavaMembers/NativeJavaPackage gate: classes materialize
 *     as inert package placeholders and can never be constructed or called.
 *     Array type names ("[Ljava.lang.Object;") are normalized before the
 *     allowlist check so the vararg console bridge keeps working.
 *
 *     The shutter gates class-NAME lookup, not reflection through an object
 *     already in scope: `console.getClass()` returns a real `Class` without
 *     consulting it, and `getClassLoader().loadClass(...)` then loads any
 *     class (A-78). `SandboxWrapFactory` therefore wraps every Java object
 *     handed to script in a NativeJavaObject whose `getClass` answers
 *     NOT_FOUND, and the loader chain is tested.
 *
 *  2. LiveConnect globals (Packages, java, javax, org, com, net, edu, io,
 *     android, androidx, host, jdk, sun, gnu, mozilla, javafx,
 *     GoogleServices) and import helpers (importClass, importPackage,
 *     JavaAdapter, JavaImporter) are deleted from the global scope. Rhino's
 *     lazy package machinery may re-expose the root namespace OBJECT, but it
 *     remains inert behind the shutter (asserted by test
 *     `Packages namespace is visible but inert`).
 *
 *  3. The global scope is SEALED and user code runs in a CHILD scope —
 *     console and the standard builtins cannot be redefined, while
 *     const/let/var/function declarations work normally in the child.
 *
 *  4. Timeout via Rhino's instruction-count observer on the evaluating
 *     thread (same-thread interruption — no cross-thread Context access),
 *     plus a dedicated daemon evaluation thread with a join deadline so a
 *     blocking native call (e.g. a synchronized console.wait) can never pin
 *     an IO-pool thread.
 *
 *  5. Memory: Rhino has no allocation cap, so the same observer aborts a run
 *     that grows the heap past a budget while the app still has headroom to
 *     report it, and a runaway interpreter recursion is stopped by Rhino's
 *     own stack-depth bound instead of exhausting the heap. A script that
 *     OOMs anyway is reported as the sandbox failure it is (never as an
 *     ordinary script error) and its worker unwinds so the Context and its
 *     heap become collectable.
 *
 *  6. The console is a PLAIN class (not ScriptableObject): Rhino wraps it in
 *     a NativeJavaObject, which is what actually exposes log/info/warn/error
 *     to script. (The v0.5.x ScriptableObject pattern silently exposed NO
 *     methods — console.log never worked; caught by the new test suite.)
 */
/** JavaScript-visible text for a Rhino value: undefined/null add nothing, integral
 *  numbers read as JS numbers (391, not 391.0), and Rhino's Undefined wrapper
 *  never leaks its Java object identity into the tool output. */
internal fun jsValueText(v: Any?): String? = when (v) {
    null -> null
    is org.mozilla.javascript.Undefined -> null
    is Number -> jsNumberText(v)
    else -> v.toString().takeIf { it != "undefined" && it != "null" }
}

private fun jsNumberText(v: Number): String = when (v) {
    is Double -> if (v.isFinite() && v == Math.rint(v) && Math.abs(v) < 1e15) v.toLong().toString() else v.toString()
    is Float -> if (v.isFinite() && v == Math.rint(v.toDouble()) && Math.abs(v) < 1e15) v.toLong().toString() else v.toString()
    else -> v.toString()
}

class JsExecTool(
    /**
     * How far the sandbox may grow the process heap past the post-globals
     * baseline before the observer aborts the run. A test seam (#131);
     * production uses [DEFAULT_MEMORY_BUDGET_BYTES].
     */
    private val memoryBudgetBytes: Long = DEFAULT_MEMORY_BUDGET_BYTES,
) : Tool {
    override val name = "js_exec"
    override val description =
        "Execute JavaScript in a hardened sandbox. Only standard ECMAScript built-ins " +
        "(Math, JSON, Array, String, …) and console.log are available — no Java class " +
        "access, no file I/O, no network. Use for quick computation, string manipulation, " +
        "or testing logic. 5 second budget."

    override val timeoutMs: Long get() = 6_000L
    override val maxCallsPerTask: Int get() = 30

    override fun schema() = JsonObject().apply {
        addProperty("type", "object")
        add("properties", JsonObject().apply {
            add("code", JsonObject().apply {
                addProperty("type", "string")
                addProperty("description", "JavaScript code to execute. Use console.log() to capture output.")
            })
        })
        add("required", com.google.gson.JsonArray().apply { add("code") })
    }

    /**
     * ContextFactory whose observeInstructionCount hook aborts evaluation once
     * the deadline passes. The hook fires on the evaluating thread — Rhino's
     * documented interruption mechanism.
     *
     * Audit L-5: a NEW factory is created per run() — the previous single
     * shared instance had @Volatile deadline/aborted state mutated by
     * concurrent evaluations, a latent race under parallel tool calls.
     */
    private class WatchdogFactory : ContextFactory() {
        @Volatile var deadline: Long = 0L
        @Volatile var aborted: Boolean = false
        @Volatile var overMemory: Boolean = false
        @Volatile var heapLimitBytes: Long = Long.MAX_VALUE

        override fun observeInstructionCount(cx: Context, instructionCount: Int) {
            val d = deadline
            if (d > 0 && System.currentTimeMillis() > d) {
                aborted = true
                // Rhino's documented abort: an Error from instruction
                // counting is EX_NO_JS_STATE, so a script's catch or finally
                // never gets control back. An EvaluatorException is a JS
                // exception instead, and `finally { return 42; }` swallows it.
                throw Error(TIMEOUT_MSG)
            }
            // #131: Rhino cannot cap allocations, so stop a growing script
            // while the app still has room to report the failure. Checked on
            // the evaluating thread, next to the deadline check.
            if (usedHeapBytes() > heapLimitBytes) {
                overMemory = true
                throw Error(MEMORY_MSG)
            }
        }

        private fun usedHeapBytes(): Long {
            val rt = Runtime.getRuntime()
            return rt.totalMemory() - rt.freeMemory()
        }
    }

    /**
     * The ONLY Java object placed in the sandbox scope. PLAIN class on
     * purpose: Rhino's WrapFactory wraps it in a GuardedJavaObject and exposes
     * exactly these public methods. Of Object's methods, wait/notify throw
     * IllegalMonitorStateException off-monitor and getClass is refused by the
     * wrapper — the one method that would hand script a reflection handle.
     */
    class SandboxConsole(
        private val stdout: StringBuilder,
        private val stderr: StringBuilder,
    ) {
        /**
         * A-83: the caller can read the streams while an abandoned worker is
         * still logging (timeout), and StringBuilder is not thread-safe. Every
         * append and every [snapshot] take this lock, so a read sees complete
         * lines instead of a torn length or a half-written line.
         */
        private val writeLock = Any()

        fun log(vararg args: Any?) = emit(stdout, args = args)
        fun info(vararg args: Any?) = emit(stdout, args = args)

        fun warn(vararg args: Any?) = emit(stderr, "WARN: ", args)

        fun error(vararg args: Any?) = emit(stderr, "ERR: ", args)

        /**
         * A script that logs inside a loop can produce gigabytes before the
         * watchdog fires; the timeout alone does not bound memory. Each stream
         * stops at [MAX_STREAM_CHARS] and says so.
         */
        private fun emit(target: StringBuilder, prefix: String = "", args: Array<out Any?>) {
            // A-197: a line that exactly filled the buffer left no room and
            // every later line was dropped without the marker. A full stream
            // must say so, whether the last write was cut or exact.
            synchronized(writeLock) {
                if (target.length >= MAX_STREAM_CHARS) {
                    markTruncated(target)
                    return
                }
            }
            // Formatting stays OUTSIDE the lock: a script object's toString
            // runs script code and may never return; the lock must cover only
            // the bounded StringBuilder writes or a snapshot could hang.
            val line = prefix + args.joinToString(" ") { fmt(it) }
            synchronized(writeLock) {
                val room = MAX_STREAM_CHARS - target.length
                if (room <= 0) {
                    markTruncated(target)
                } else if (line.length <= room) {
                    target.appendLine(line)
                } else {
                    target.appendLine(line.take(room))
                    markTruncated(target)
                }
            }
        }

        /** One marker per stream, even after the buffer is exactly full. */
        private fun markTruncated(target: StringBuilder) {
            if (!target.contains("output truncated at")) {
                target.appendLine("… output truncated at ${MAX_STREAM_CHARS / 1024} KB")
            }
        }

        /**
         * A consistent view of both streams, taken under the lock [emit]
         * writes with. Never call toString on the buffers directly: an
         * abandoned worker may still be appending.
         */
        internal fun snapshot(): Pair<String, String> = synchronized(writeLock) {
            stdout.toString() to stderr.toString()
        }

        private fun fmt(v: Any?): String = when (v) {
            null -> "null"
            is String -> v
            is Number -> jsNumberText(v)
            is Boolean -> v.toString()
            else -> v.toString()
        }

        private companion object {
            const val MAX_STREAM_CHARS = 64 * 1024
        }
    }

    /**
     * The ONLY Java classes the sandbox exposes (beyond Rhino internals and
     * the console bridge): immutable java.lang types needed for JS↔Java value
     * coercion. Runtime, ProcessBuilder, System, Class, reflect, io, net and
     * every app/Android class are DENIED.
     */
    private val allowedClasses: Set<String> = setOf(
        "java.lang.String", "java.lang.Object", "java.lang.Boolean", "java.lang.Character",
        "java.lang.Number", "java.lang.Integer", "java.lang.Long", "java.lang.Double",
        "java.lang.Float", "java.lang.Short", "java.lang.Byte", "java.lang.Math",
        "java.lang.StringBuilder", "java.lang.CharSequence", "java.lang.Comparable",
        "java.lang.Iterable", "java.lang.Void", "java.lang.ArithmeticException",
        "java.lang.Exception", "java.lang.RuntimeException", "java.lang.Error",
        "java.lang.Throwable", "java.lang.IllegalArgumentException",
        "java.lang.IllegalStateException", "java.lang.IndexOutOfBoundsException",
        "java.lang.NullPointerException", "java.lang.UnsupportedOperationException",
        "java.lang.NumberFormatException", "java.lang.StackTraceElement",
    )

    /**
     * A wrapped Java object whose `getClass` is NOT_FOUND.
     *
     * ClassShutter.visibleToScripts is consulted before Rhino looks up a class
     * NAME (its javadoc: "the class name lookup is not performed" when it
     * answers false). It never sees Object.getClass, which returns a `Class`
     * the script can call getClassLoader()/getSuperclass()/getDeclaredMethods()
     * on — Rhino's maintainer's own standard escape (mozilla/rhino#1710).
     * Answering NOT_FOUND for that one property makes the call site fail as an
     * ordinary JavaScript TypeError, before any reflection object exists.
     */
    private class GuardedJavaObject(
        scope: Scriptable,
        javaObject: Any?,
        staticType: TypeInfo,
    ) : NativeJavaObject(scope, javaObject, staticType) {
        override fun get(name: String, start: Scriptable): Any? =
            if (name == "getClass") Scriptable.NOT_FOUND else super.get(name, start)
    }

    /** Wraps every Java object exposed to script in a [GuardedJavaObject]. */
    private class SandboxWrapFactory : WrapFactory() {
        override fun wrapAsJavaObject(
            cx: Context,
            scope: Scriptable,
            javaObject: Any?,
            staticType: TypeInfo,
        ): Scriptable = GuardedJavaObject(scope, javaObject, staticType)
    }

    private val classShutter = ClassShutter { className -> isClassVisible(className) }

    /**
     * The shutter gate. Rhino reports ARRAYS in JVM notation
     * ("[Ljava.lang.Object;") — markers are stripped before matching so the
     * vararg console bridge (log(Object[])) is not misread as an unknown
     * class. Rhino internals, the console bridge's own classes, and the
     * immutable java.lang allowlist are visible; everything else is denied.
     */
    private fun isClassVisible(className: String): Boolean {
        var name = className
        while (name.startsWith("[")) {
            name = name.removePrefix("[")
            if (name.startsWith("L") && name.endsWith(";")) {
                name = name.substring(1, name.length - 1)
            }
        }
        if (name.startsWith("org.mozilla.javascript.")) return true
        if (name.startsWith("host.vorv.tools.JsExecTool")) return true
        return name in allowedClasses
    }

    /** LiveConnect globals and import helpers — deleted from the global scope. */
    private val liveConnectGlobals = listOf(
        "Packages", "java", "javax", "org", "com", "net", "edu", "io",
        "android", "androidx", "host", "jdk", "sun", "gnu", "mozilla",
        "javafx", "GoogleServices",
        "importClass", "importPackage", "JavaAdapter", "JavaImporter",
    )

    override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult = withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        val code = input.get("code")?.asString
            ?: return@withContext ToolResult(ok = false, output = "", error = "missing code",
                durationMs = System.currentTimeMillis() - t0)

        val console = SandboxConsole(StringBuilder(), StringBuilder())
        val resultRef = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val errorRef = java.util.concurrent.atomic.AtomicReference<String?>(null)
        var timedOut = false

        // Per-run factory (audit L-5): no state is shared between evaluations.
        val factory = WatchdogFactory()

        // Evaluation runs on a dedicated daemon thread: a blocking native
        // call inside the sandbox can never pin an IO-pool thread — the join
        // deadline bounds it.
        val worker = Thread {
            val cx = factory.enterContext()
            try {
                cx.setOptimizationLevel(-1)          // interpreted: required for the observer
                // #131: interpreted functions keep their frames on the heap,
                // so unbounded recursion is an OOM source Rhino itself guards.
                cx.setMaximumInterpreterStackDepth(MAX_INTERPRETER_STACK_DEPTH)
                cx.languageVersion = Context.VERSION_ES6
                // Rhino's setClassShutter has no public getter — synthetic
                // property syntax doesn't apply; call the setter directly.
                cx.setClassShutter(classShutter)
                cx.wrapFactory = SandboxWrapFactory()
                cx.instructionObserverThreshold = 10_000

                val global = cx.initStandardObjects(null, false)
                global.put("console", global, console)
                for (name in liveConnectGlobals) global.delete(name)
                global.sealObject()

                // Child scope: user declarations land here; the sealed global
                // (console + builtins) cannot be tampered with.
                val child = cx.newObject(global)
                child.prototype = global
                child.parentScope = global

                factory.aborted = false
                factory.overMemory = false
                // Baseline AFTER the globals exist, so only the script's own
                // growth counts. Never grant more than half the remaining
                // heap: the app must survive to report the failure.
                val rt = Runtime.getRuntime()
                val used = rt.totalMemory() - rt.freeMemory()
                val free = (rt.maxMemory() - used).coerceAtLeast(0L)
                factory.heapLimitBytes = used + minOf(memoryBudgetBytes, free / 2)
                factory.deadline = System.currentTimeMillis() + SANDBOX_TIMEOUT_MS
                try {
                    val result = cx.evaluateString(child, code, "vorv-sandbox.js", 1, null)
                    resultRef.set(jsValueText(result))
                } catch (e: EvaluatorException) {
                    errorRef.set(e.message ?: e.toString())
                } catch (_: OutOfMemoryError) {
                    // #131: the budget should fire first, but one allocation
                    // larger than the remaining heap can still OOM. Report it
                    // as a sandbox failure, and let this worker unwind so its
                    // Context and heap become collectable.
                    errorRef.set(OUT_OF_MEMORY_MSG)
                } catch (e: Error) {
                    // The observer's Error is not catchable by script. Map the
                    // guard flags rather than trusting the exception message.
                    errorRef.set(
                        when {
                            factory.aborted -> TIMEOUT_MSG
                            factory.overMemory -> MEMORY_MSG
                            else -> e.message ?: e.toString()
                        }
                    )
                } catch (t: Throwable) {
                    // M-11 (code review, 2026-11): this used to catch Exception
                    // only. A StackOverflowError that slips past Rhino's own
                    // guards — e.g. JSON.parse on deeply nested arrays, which
                    // recurses in Rhino's unguarded native Java JSON parser
                    // (verified: raw java.lang.StackOverflowError on Rhino
                    // 1.7.15.1) — killed this worker thread WITHOUT setting
                    // errorRef, and the tool then reported ok=true with output
                    // "(no output)": a fabricated success for exactly the
                    // failure the sandbox exists to catch. Errors are RESULTS
                    // here, not crashes: this thread's only job is the
                    // evaluation, errorRef is the honest channel, and the
                    // dedicated-thread design keeps the caller's thread safe
                    // either way.
                    errorRef.set(t.message ?: t.toString())
                } finally {
                    factory.deadline = 0L
                }
            } finally {
                Context.exit()
            }
        }.apply { isDaemon = true; start() }

        worker.join(SANDBOX_TIMEOUT_MS + JOIN_MARGIN_MS)
        if (worker.isAlive) {
            timedOut = true
            worker.interrupt()
        }

        val error = errorRef.get()
        // #131: once a guard fires the run is aborted, whatever the script did
        // with the exception. ok must never be true beside a guard-derived
        // error (the memory path used to produce exactly that contradiction),
        // and a swallowed abort must not smuggle its return value into output.
        val guarded = factory.aborted || factory.overMemory
        val returnValue = if (timedOut || guarded) null else resultRef.get()
        // A-83: the worker may still be alive (timeout) and logging through
        // SandboxConsole; snapshot under its lock instead of reading the
        // StringBuilders while it appends.
        val (stdout, stderr) = console.snapshot()

        ToolResult(
            ok = !timedOut && !guarded && error == null,
            output = buildString {
                if (stdout.isNotEmpty()) append(stdout.trim())
                if (returnValue != null && returnValue != "undefined") {
                    if (isNotEmpty()) append("\n")
                    append("=> $returnValue")
                }
                if (isEmpty()) append("(no output)")
            },
            stderr = stderr.trim(),
            error = when {
                timedOut -> TIMEOUT_MSG
                factory.aborted -> TIMEOUT_MSG
                factory.overMemory -> MEMORY_MSG
                error != null -> error
                else -> null
            },
            durationMs = System.currentTimeMillis() - t0,
            citation = Citation("exec", ctx.taskId, "exec iter ${ctx.iteration}"),
        )
    }

    private companion object {
        const val SANDBOX_TIMEOUT_MS = 5_000L
        const val JOIN_MARGIN_MS = 1_500L
        const val TIMEOUT_MSG = "Execution timed out after $SANDBOX_TIMEOUT_MS ms"
        const val MEMORY_MSG = "Script exceeded the sandbox memory budget"
        const val OUT_OF_MEMORY_MSG = "Script exhausted the sandbox heap (OutOfMemoryError)"

        /** Rhino's own heap-backed interpreter frames: enough for real code, far from the heap. */
        const val MAX_INTERPRETER_STACK_DEPTH = 512

        /** 64 MB of script growth: generous for a phone tool, bounded for the app. */
        const val DEFAULT_MEMORY_BUDGET_BYTES = 64L * 1024 * 1024
    }
}
