package host.vorv.tools

import android.content.Context
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import host.vorv.computer.AndroidJsSandbox
import host.vorv.computer.Computer
import host.vorv.computer.ComputerHome
import host.vorv.computer.ComputerProbe
import host.vorv.computer.JsEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * computer_run — run a program on the app's own computer.
 *
 * This is the single entry point the model uses for "write code and execute
 * it" that does not involve Termux, a shell, or any external app. It picks a
 * runtime the APK actually ships (see [ComputerProbe]), runs the program with
 * a hard deadline, and reports real output — including the reason when a
 * runtime is unavailable, so the model cannot mistake refusal for success.
 *
 * kind=js runs through [Computer]'s JS engine. kind=python deliberately does
 * NOT get a second engine: it delegates to `python_exec`, so there is one
 * interpreter, one sandbox and one consent gate. A `PythonEngine` class used to
 * sit in `computer/` for this and was never constructed by anything (F-7).
 */
class ComputerTool(
    private val appContext: Context,
    /**
     * A-75: the [python_exec] instance from the roster, so a hot patch of
     * PythonExecTool applies here too. Constructing a second one made the
     * roster's patchable instance and this one disagree about consent state
     * and about which class actually ran.
     */
    private val python: Tool,
) : Tool {

    override val name = "computer_run"
    override val description =
        "Run a program on the app's own computer (no Termux, no shell, no external app). " +
            "kind=js runs JavaScript (computation, algorithms, JSON/string work; no file or " +
            "network access); kind=python runs Python 3.11 in the sandboxed interpreter. " +
            "Use it to actually execute code you wrote and see the real output."

    override val timeoutMs: Long get() = 65_000L
    override val maxCallsPerTask: Int get() = 25

    override fun schema() = JsonObject().apply {
        addProperty("type", "object")
        add("properties", JsonObject().apply {
            add("kind", JsonObject().apply {
                addProperty("type", "string")
                add("enum", JsonArray().apply { add("js"); add("python") })
                addProperty("description", "Which runtime to use.")
            })
            add("code", JsonObject().apply {
                addProperty("type", "string")
                addProperty("description", "Program source. Use console.log()/print() to produce output.")
            })
            add("timeout_ms", JsonObject().apply {
                addProperty("type", "integer")
                addProperty("description", "Optional budget, default 10000, max 60000.")
            })
            // 0.9.93: kind=python runs through python_exec, which asks the
            // owner for permission and needs the plan with it. The plan was
            // dropped on the way, so every first python run was refused with
            // "the permission request carried no plan" — however good the
            // plan the model had written.
            add(host.vorv.agent.ConsentPlan.FIELD, host.vorv.agent.ConsentPlan.schema())
        })
        add("required", JsonArray().apply { add("kind"); add("code") })
    }

    override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult =
        withContext(Dispatchers.IO) {
            // #139/#140: an explicit JSON null is a present value whose
            // asString/asLong throws UnsupportedOperationException. Each read
            // treats null like an absent field, so the tool answers honestly
            // instead of failing out of run() with a raw exception.
            val kind = input.get("kind")?.takeIf { !it.isJsonNull }?.asString?.trim()?.lowercase()
                ?: return@withContext fail("kind is required (js or python)")
            val code = input.get("code")?.takeIf { !it.isJsonNull }?.asString
                ?: return@withContext fail("code is required")
            val budget = (input.get("timeout_ms")?.takeIf { !it.isJsonNull }?.asLong ?: 10_000L)
                .coerceIn(1_000L, 60_000L)
            val started = System.currentTimeMillis()

            when (kind) {
                "js" -> runJs(code, budget, started)
                "python" -> runPython(code, ctx, budget, started, input)
                else -> fail("unknown kind '$kind' — use js or python")
            }
        }

    private suspend fun runJs(code: String, budget: Long, started: Long): ToolResult {
        val home = ComputerHome(ComputerProbe.home(appContext).root)
        // Review #16: the JS interpreter runs in the killable `:js` process.
        val computer = Computer(home, listOf(JsEngine(sandbox = AndroidJsSandbox(appContext))), ComputerHome.DEFAULT_QUOTA)
        // A-44: the quota check needs an estimate; leaving it at the default
        // 0 made the promise "refuses work that would push past quota" true
        // only for a tree that was already full. The program text is the
        // working set this entry point can measure before the run.
        val estimatedBytes = code.toByteArray(Charsets.UTF_8).size.toLong()
        return when (val outcome = computer.run("js", code, budget, estimatedBytes)) {
            is Computer.Outcome.Ok -> ToolResult(
                ok = true,
                output = outcome.output.joinToString("\n").ifBlank { "(no output)" },
                durationMs = System.currentTimeMillis() - started,
                citation = Citation("exec", "computer:js", "js on device"),
            )
            is Computer.Outcome.TimedOut -> fail(
                "timed out after ${outcome.budgetMs} ms — output so far:\n" +
                    outcome.output.joinToString("\n"),
            )
            is Computer.Outcome.Failed -> fail("js failed: ${outcome.detail}")
            is Computer.Outcome.Refused -> fail(outcome.reason)
        }
    }

    /**
     * Python goes through the existing hardened `python_exec` path rather than
     * a second sandbox: one interpreter, one set of guards, one place to fix.
     */
    private suspend fun runPython(
        code: String,
        ctx: ToolContext,
        budget: Long,
        started: Long,
        input: JsonObject,
    ): ToolResult {
        val ready = ComputerProbe.capabilities(appContext).firstOrNull { it.id == "python" }
        if (ready?.ready != true) return fail(ready?.detail ?: "python is not available on this device")
        val result = python.run(pythonRequest(code, budget, input), ctx)
        return result.copy(durationMs = System.currentTimeMillis() - started)
    }

    /**
     * 0.9.93: the request handed to `python_exec`.
     *
     * It must carry the plan the model wrote. `python_exec` asks the owner for
     * permission using that plan, and the old code built a fresh object with
     * only `code` and `timeout_ms`, so the request always arrived with no plan
     * and was refused with "the permission request carried no plan" however
     * good the plan had been.
     *
     * An incomplete plan is NOT copied: `python_exec` must still refuse, so
     * the failure stays fail-closed.
     */
    internal fun pythonRequest(code: String, budget: Long, input: JsonObject): JsonObject =
        JsonObject().apply {
            addProperty("code", code)
            addProperty("timeout_ms", budget)
            val plan = host.vorv.agent.ConsentPlan.parse(input.get(host.vorv.agent.ConsentPlan.FIELD))
            if (plan != null) add(host.vorv.agent.ConsentPlan.FIELD, plan.toJson())
        }

    private fun fail(message: String) = ToolResult(
        ok = false,
        output = "",
        durationMs = 0,
        error = message,
        stderr = message,
    )
}
