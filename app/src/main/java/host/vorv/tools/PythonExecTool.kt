package host.vorv.tools

import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * python_exec — run Python 3.11 locally via Chaquopy in a layered sandbox
 * (audit finding C-2).
 *
 * Sandbox layers (implemented in vorv_runner.py, self-tested by
 * test_vorv_sandbox.py in CI):
 *   1. CPython audit hook blocking file/process/socket operations
 *   2. Restricted __builtins__ (no open/eval/exec/compile/__import__; dunder
 *      getattr guard)
 *   3. Import whitelist — pure-computation stdlib only (math, json, re,
 *      datetime, statistics, ...)
 *   4. Time budget via a trace watchdog
 *   5. The real builtins module is disarmed (import/eval/exec/compile/open)
 *      for the duration of each run, so a builtin function's `__self__`
 *      cannot walk back to the modules layers 1-3 keep away (finding 17)
 *
 * HONEST capability statement (the v0.5.x description falsely claimed
 * "cannot access files outside the agent's workspace" and that the requests
 * package was available):
 *  - The 'requests' package is NOT available (Chaquopy ships stdlib only).
 *  - Network and file access are blocked by the sandbox, not merely by
 *    policy. Legitimate pure-computation code runs fine.
 *  - Residual limit: C-extension compute cannot be interrupted mid-call;
 *    such calls hard-timeout at the Kotlin join and leak a daemon thread.
 */
/**
 * Waits for the Python worker thread. Split out so the STOP path can be
 * tested without starting Chaquopy.
 *
 * Returns true when the worker finished, false when the hard timeout passed.
 */
internal suspend fun joinPythonWorker(
    worker: Thread,
    timeoutMs: Long,
    onStop: () -> Unit,
    onStillRunning: () -> Unit = {},
): Boolean {
    val deadline = System.nanoTime() + timeoutMs * 1_000_000L
    while (worker.isAlive) {
        try {
            currentCoroutineContext().ensureActive()
        } catch (e: kotlinx.coroutines.CancellationException) {
            // STOP must not wait for the join timeout. Ask Python to stop,
            // give it a short moment to leave the trace hook, then propagate.
            onStop()
            worker.join(250)
            if (worker.isAlive) onStillRunning()
            throw e
        }
        val remainingMs = (deadline - System.nanoTime()) / 1_000_000L
        if (remainingMs <= 0) return false
        worker.join(minOf(50L, remainingMs))
    }
    return true
}

class PythonExecTool(private val appContext: android.content.Context) : Tool {
    override val name = "python_exec"
    override val description =
        "Execute Python 3.11 in a layered sandbox: pure computation with the standard " +
        "library only (math, json, re, datetime, statistics, collections, ...). " +
        "File access, network, subprocesses and non-whitelisted imports are BLOCKED " +
        "and will raise an error. The first execution per task asks the user for " +
            "confirmation (in-process sandboxing is hardening, not a barrier). " +
            "Use print() to capture output. 30s max timeout."

    override val timeoutMs: Long get() = 35_000L
    override val maxCallsPerTask: Int get() = 30

    override fun schema() = JsonObject().apply {
        addProperty("type", "object")
        add("properties", JsonObject().apply {
            add("code", JsonObject().apply {
                addProperty("type", "string")
                addProperty("description", "Python code to execute. Use print() to write to stdout.")
            })
            add("timeout_ms", JsonObject().apply {
                addProperty("type", "integer")
                addProperty("description", "Optional timeout in milliseconds. Default 10000, max 30000.")
            })
            // The owner reads these five lines before the first run.
            add(host.vorv.agent.ConsentPlan.FIELD, host.vorv.agent.ConsentPlan.schema())
        })
        add("required", com.google.gson.JsonArray().apply {
            add("code"); add(host.vorv.agent.ConsentPlan.FIELD)
        })
    }

    /**
     * One interpreter, one gate — for the WHOLE process (#132).
     *
     * The interpreter, its sys.stdout and its sandbox are process-global, so
     * the state that serialises and gates them must be too. ComputerTool
     * creates a PythonExecTool per computer_run; while this state was
     * per-instance, two of those instances ran two scripts at once inside the
     * one interpreter (interleaved output, shared scrubbed modules) and
     * re-asked for consent the task had already granted.
     */
    private companion object {
        /** sys.stdout is process-global; concurrent runs would interleave. */
        val runMutex = Mutex()

        /**
         * Per-task one-shot consent (audit C-1), process-global like the
         * interpreter it gates.
         *
         * M-8 (code review, 2026-11): FAIL-CLOSED tri-state. The old
         * `putIfAbsent(taskId, true)` marked the task consented BEFORE the
         * dialog even opened — if `confirm()` threw (UI bridge glitch) or the
         * tool timed out mid-dialog, the leftover `true` meant the model's
         * plain RETRY skipped the gate entirely and ran the code unconsented.
         * Now: `false` = asked/pending (a concurrent parallel call fails
         * closed honestly), `true` = granted (written only AFTER an explicit
         * allow), absent = not asked (denials, exceptions and cancellations
         * all clean up so the next call re-asks — never silently runs).
         */
        val consentedTasks = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

        /**
         * M-9 (code review, 2026-11-20): a run that blew the hard Kotlin wall
         * is STILL INSIDE CPython — the daemon thread cannot be killed, and
         * the lock is released on return. The old code therefore let the
         * model's very next python_exec start a second script in the same
         * interpreter while the first was still executing, with the sandbox's
         * global state (scrubbed modules, audit hook, stdout) shared between
         * them. Once that has happened this process can no longer promise
         * one-run-at-a-time, so the tool refuses further executions and says
         * why; a restart clears it.
         */
        @Volatile
        var runawayInterpreter = false
    }

    /** Test hook: how a hard-timeout leak is detected without a real stall. */
    internal fun isRunawayForTest(): Boolean = runawayInterpreter

    /** Test hook: simulate the state a hard timeout leaves behind. */
    internal fun markRunawayForTest() { runawayInterpreter = true }

    /** Test hook: forget the process-global interpreter state between tests. */
    internal fun resetSharedStateForTest() {
        runawayInterpreter = false
        consentedTasks.clear()
    }

    override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult = withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        val code = input.get("code")?.asString
            ?: return@withContext ToolResult(ok = false, output = "", error = "missing code",
                durationMs = System.currentTimeMillis() - t0)
        val timeoutMs = (input.get("timeout_ms")?.takeIf { !it.isJsonNull }?.asInt ?: 10_000)
            .coerceIn(500, 30_000)

        // ---- audit C-1: user consent on the first execution of this task ----
        when (consentedTasks.putIfAbsent(ctx.taskId, false)) {
            null -> {
                // First call for this task: we own the ask.
                if (ctx.confirm == null && ctx.decide == null && ctx.decidePlan == null) {
                    consentedTasks.remove(ctx.taskId)
                    return@withContext ToolResult(
                        ok = false, output = "", durationMs = System.currentTimeMillis() - t0,
                        error = "User confirmation bridge unavailable — refusing to run " +
                            "python_exec (fail closed).",
                    )
                }
                // N-I4: the COMPLETE program is shown — never truncated, no
                // matter how long. The user approves exactly what they see.
                val decision = try {
                    ctx.askConsent(
                        plan = host.vorv.agent.ConsentPlan.parse(
                            input.get(host.vorv.agent.ConsentPlan.FIELD),
                        ),
                        rawLabel = "the exact code",
                        rawDetail = code,
                    )
                } catch (e: kotlinx.coroutines.CancellationException) {
                    // User STOP or tool timeout mid-dialog: clean the pending
                    // entry so a retry re-asks, then propagate the cancellation.
                    consentedTasks.remove(ctx.taskId)
                    throw e
                }
                // A-198: the bridge's own failure is a state now, not a throw.
                // Clean up and FAIL CLOSED with the cause — the old code left
                // the task marked consented here, so the model's plain retry
                // ran the code unconsented.
                if (decision is host.vorv.agent.ConsentDecision.FAILED) {
                    consentedTasks.remove(ctx.taskId)
                    return@withContext ToolResult(
                        ok = false, output = "", durationMs = System.currentTimeMillis() - t0,
                        error = consentFailureText(
                            decision.reason, "python_exec", "Nothing was executed.",
                        ),
                    )
                }
                if (decision != host.vorv.agent.ConsentDecision.ALLOWED) {
                    consentedTasks.remove(ctx.taskId)
                    return@withContext ToolResult(
                        ok = false, output = "", durationMs = System.currentTimeMillis() - t0,
                        error = when (decision) {
                            host.vorv.agent.ConsentDecision.NO_ANSWER ->
                                noAnswerText("the Python code")
                            host.vorv.agent.ConsentDecision.UNEXPLAINED ->
                                noPlanText("the Python code")
                            else -> "User DENIED python execution. Nothing ran. Do not claim it did."
                        },
                    )
                }
                // Granted — and ONLY now does the task count as consented.
                consentedTasks[ctx.taskId] = true
            }
            false -> {
                // A parallel call for the same task while the dialog is up:
                // fail closed honestly instead of racing the pending ask.
                return@withContext ToolResult(
                    ok = false, output = "", durationMs = System.currentTimeMillis() - t0,
                    error = "The python consent dialog for this task is already open — wait " +
                        "for the user's answer, then retry.",
                )
            }
            true -> {
                // Already granted earlier in this task — no gate to run;
                // proceed straight to execution below.
            }
        }

        if (runawayInterpreter) {
            return@withContext ToolResult(
                ok = false, output = "", durationMs = System.currentTimeMillis() - t0,
                error = "python_exec is unavailable for the rest of this session: an " +
                    "earlier run exceeded the hard timeout and is still executing inside " +
                    "the Python interpreter, which cannot be interrupted. Running another " +
                    "script now would run two at once in the same interpreter. Restart the " +
                    "app, or use another tool.",
            )
        }

        runMutex.withLock {
            // #133: a start that failed used to be remembered as started (the
            // flag was set before the attempt), so every later call skipped
            // the start and died in Python.getInstance(). The interpreter's
            // own state is the truth, so a failed start is retried. The mutex
            // also keeps two callers from starting it at the same time.
            if (!Python.isStarted()) {
                try {
                    Python.start(AndroidPlatform(appContext))
                } catch (e: Throwable) {
                    // A native runtime that is missing from this install
                    // throws UnsatisfiedLinkError, not Exception. That is a
                    // failed start to report, not an error to throw out of
                    // the tool, and it must stay retryable: isStarted() is
                    // still false, so the next call tries again.
                    return@withContext ToolResult(ok = false, output = "",
                        error = "Python init failed: ${e.message}",
                        durationMs = System.currentTimeMillis() - t0)
                }
            }
            try {
                val py = Python.getInstance()
                val runner = py.getModule("vorv_runner")
                    ?: return@withContext ToolResult(ok = false, output = "",
                        error = "vorv_runner module not found",
                        durationMs = System.currentTimeMillis() - t0)

                // Run in a separate thread so we can enforce a hard wall-clock cap
                // (covers C-extension stalls the Python-side watchdog can't interrupt).
                val resultRef = java.util.concurrent.atomic.AtomicReference<com.chaquo.python.PyObject?>(null)
                val errRef = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)

                val worker = Thread {
                    try {
                        resultRef.set(runner.callAttr("run_code", code, timeoutMs))
                    } catch (e: Throwable) {
                        errRef.set(e)
                    }
                }.apply { isDaemon = true; start() }

                val finished = joinPythonWorker(
                    worker = worker,
                    timeoutMs = (timeoutMs + 3_000).toLong(),
                    onStop = {
                        try {
                            runner.callAttr("request_stop")
                        } catch (e: Throwable) {
                            Attempt.note("ask Python to stop", e)
                        }
                    },
                    onStillRunning = {
                        // A native call that ignored the tracer cannot be
                        // interrupted; poison the interpreter like M-9 so no
                        // second script runs beside the stopped one.
                        runawayInterpreter = true
                    },
                )
                if (!finished) {
                    // M-9: the thread is still inside CPython and cannot be
                    // stopped. Poison the interpreter so no second script can
                    // start alongside it (see runawayInterpreter).
                    runawayInterpreter = true
                    return@withContext ToolResult(
                        ok = false,
                        output = "",
                        error = "Python execution hard-timed-out after ${timeoutMs}ms " +
                            "(uninterruptible native call; the sandbox trace watchdog also fired). " +
                            "python_exec will refuse further runs until the app restarts.",
                        durationMs = System.currentTimeMillis() - t0,
                    )
                }

                errRef.get()?.let { e ->
                    return@withContext ToolResult(
                        ok = false,
                        output = "",
                        error = "Python threw: ${e.message}",
                        durationMs = System.currentTimeMillis() - t0,
                    )
                }

                val result = resultRef.get()
                    ?: return@withContext ToolResult(ok = false, output = "",
                        error = "no result returned",
                        durationMs = System.currentTimeMillis() - t0)

                val ok = result.callAttr("get", "ok")?.toBoolean() ?: false
                val stdout = result.callAttr("get", "stdout")?.toString() ?: ""
                val stderr = result.callAttr("get", "stderr")?.toString() ?: ""
                val errorStr = result.callAttr("get", "error")?.toString()
                val error = errorStr?.takeIf { it != "None" && it.isNotBlank() }

                ToolResult(
                    ok = ok,
                    output = stdout.ifBlank { if (ok) "(no stdout)" else "" },
                    stderr = stderr,
                    error = error ?: pythonFailureReason(ok, stderr),
                    durationMs = System.currentTimeMillis() - t0,
                    citation = Citation("exec", ctx.taskId, "python iter ${ctx.iteration}"),
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                // STOP: a stopped run is not a tool result and must never be
                // saved as a completed task.
                throw e
            } catch (e: Exception) {
                ToolResult(
                    ok = false,
                    output = "",
                    error = "Python execution failed: ${e.message}",
                    durationMs = System.currentTimeMillis() - t0,
                )
            }
        }
    }
}

/**
 * A failed python_exec must never be a bare `{"ok":false}`. The real screen
 * on 2026-12-15 showed exactly that: the Python result carried ok=false with
 * no error and no stdio, so the owner saw no reason at all. Keep the Python
 * error when it exists; otherwise say plainly that none was given.
 */
internal fun pythonFailureReason(ok: Boolean, stderr: String): String? {
    if (ok) return null
    val detail = stderr.trim()
    return if (detail.isNotEmpty()) {
        "Python execution failed: $detail"
    } else {
        "Python execution failed and the sandbox gave no error message " +
            "(the interpreter may not have started on this device). Nothing was run."
    }
}
