package host.vorv.reason

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import host.vorv.kernel.KernelApi
import host.vorv.kernel.KernelEventSink
import host.vorv.kernel.ToolExecutor
import host.vorv.kernel.TraceStep
import host.vorv.llm.Llm
import host.vorv.tools.Citation
import host.vorv.tools.Tool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.SharedFlow

/**
 * KernelApi implementation for the reasoning core (docs/PLAN-REASONING-CORE.md §6/§11).
 *
 * - A proof already in the belief store answers without a model call.
 * - A verified procedure whose tool schemas still match runs through the shared
 *   ToolExecutor without a model call; a failed step demotes it.
 * - Everything else delegates to the wrapped kernel, whose trace is exposed.
 *
 * The wrapped kernel and this kernel share one ToolExecutor, so validation,
 * timeouts, full-output persistence and skill recording are the same code.
 */
class ReasoningKernel(
    private val wrapped: KernelApi,
    private val core: ReasoningCore,
    private val tools: List<Tool>,
    private val toolExecutor: ToolExecutor,
    private val skillLibrary: SkillLibrary? = null,
    private val eventSink: KernelEventSink? = null,
    private val synchronizer: FlatMemorySynchronizer? = null,
) : KernelApi {

    override val trace: SharedFlow<TraceStep> get() = wrapped.trace

    override suspend fun emitTelemetry(tokensPerSecond: Float, generateMs: Long, engine: String) {
        wrapped.emitTelemetry(tokensPerSecond, generateMs, engine)
    }

    override suspend fun run(
        taskId: String,
        prompt: String,
        llm: Llm,
        workspaceUri: String?,
        confirm: (suspend (String) -> Boolean)?,
        decide: (suspend (String) -> host.vorv.agent.ConsentDecision)?,
        decidePlan: (suspend (host.vorv.agent.ConsentRequest) -> host.vorv.agent.ConsentDecision)?,
    ): KernelApi.TaskResult {
        val goal = SkillLibrary.taskLabel(prompt)
        // The flat-memory -> truth bridge runs first: a fact the user stored
        // earlier must be provable before the controller decides to answer.
        // A failure here must not break the task, so it is logged and the
        // task continues with whatever the truth layer already holds.
        synchronizer?.let { sync ->
            try {
                val report = sync.sync()
                if (report.imported > 0 || report.retracted > 0) {
                    logEpisode(
                        "flat_memory_sync",
                        "imported ${report.imported}, retracted ${report.retracted} of ${report.scanned} rows",
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logEpisode("reasoning_error", "flat memory sync failed: ${e.message ?: e.javaClass.simpleName}")
            }
        }
        // 0.9.91: an action request must never be ANSWERED or STOPPED by the
        // controller. The controller works from proof in the belief store, and
        // a request to DO something ("delete the wifi scanner", "install the
        // wifi scanner") is not a question the store can settle. Answering it
        // — or stopping it as "contradictory" — left the owner's work undone
        // with nothing run and no model ever asked. Such a request now falls
        // through to the full model/tool kernel. A controller that calls a
        // TOOL directly is still allowed: that does the work.
        val actionRequest = host.vorv.kernel.CognitiveKernel.looksLikeActionRequest(prompt)
        val action = try {
            core.decide(goal, core.workingMemory, Controller.Budget())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logEpisode("reasoning_error", "controller failed: ${e.message ?: e.javaClass.simpleName}")
            null
        }

        when (action) {
            is Controller.Action.Answer -> {
                if (!actionRequest) {
                    // The citation must point at what a reader can open: the flat
                    // memory row the evidence came from, not the internal evidence
                    // id.
                    val refs = core.citationRefsOf(action.derivation.evidenceIds).take(8)
                    val citations = refs.map {
                        Citation("memory", it, "reasoning proof")
                    }
                    logEpisode(
                        "reasoning_answer",
                        "Answered from proof: ${action.term.key} confidence ${Controller.format(action.confidence)}",
                        """{"taskId":"$taskId","confidence":${action.confidence}}""",
                    )
                    return KernelApi.TaskResult(
                        ok = true,
                        answer = action.text,
                        iterations = 1,
                        citations = citations,
                        toolCalls = 0,
                    )
                }
            }

            is Controller.Action.Stop -> {
                if (!actionRequest) {
                    logEpisode("reasoning_stop", action.reason)
                    return KernelApi.TaskResult(
                        ok = false,
                        answer = "Stopped: ${action.reason}",
                        iterations = 1,
                        citations = emptyList(),
                        toolCalls = 0,
                        error = action.reason,
                    )
                }
            }

            is Controller.Action.CallTool -> {
                val call = Llm.ToolCall(
                    id = "controller-${taskId.take(8)}",
                    name = action.tool,
                    arguments = JsonObject().apply {
                        action.args.forEach { (k, v) -> addProperty(k, v) }
                    }.toString(),
                )
                val outcome = toolExecutor.execute(
                    request = call,
                    taskId = taskId,
                    iteration = 1,
                    callIndex = 1,
                    workspaceUri = workspaceUri,
                    confirm = confirm,
                    decide = decide,
                    decidePlan = decidePlan,
                )
                val result = outcome.result
                if (outcome.executed && result != null) {
                    return KernelApi.TaskResult(
                        ok = result.ok,
                        answer = result.output.ifBlank {
                            if (result.ok) "Done: ${action.tool}" else "Error: ${result.error ?: "tool failed"}"
                        },
                        iterations = 1,
                        citations = listOfNotNull(result.citation),
                        toolCalls = 1,
                        error = result.error,
                    )
                }
                return KernelApi.TaskResult(
                    ok = false,
                    answer = outcome.error ?: "Tool ${action.tool} could not run",
                    iterations = 1,
                    citations = emptyList(),
                    toolCalls = 0,
                    error = outcome.error ?: "tool_failed",
                )
            }

            is Controller.Action.AskModel, null -> Unit
        }

        if (skillLibrary != null && goal.isNotEmpty()) {
            val procedure = try {
                skillLibrary.findReusable(goal, tools, taskId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logEpisode("reasoning_error", "procedure lookup failed: ${e.message ?: e.javaClass.simpleName}")
                null
            }
            if (procedure != null) {
                val reused = tryReuseProcedure(
                    procedure = procedure,
                    taskId = taskId,
                    prompt = prompt,
                    workspaceUri = workspaceUri,
                    confirm = confirm,
                    decide = decide,
                    decidePlan = decidePlan,
                )
                if (reused != null) return reused
            }
        }

        val result = wrapped.run(taskId, prompt, llm, workspaceUri, confirm, decide, decidePlan)
        if (skillLibrary != null) {
            try {
                if (result.ok) {
                    skillLibrary.completeTask(taskId, goal, true)
                } else {
                    skillLibrary.discardTask(taskId)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logEpisode("reasoning_error", "procedure promotion failed: ${e.message ?: e.javaClass.simpleName}")
            }
        }
        return result
    }

    private suspend fun tryReuseProcedure(
        procedure: Procedure,
        taskId: String,
        prompt: String,
        workspaceUri: String?,
        confirm: (suspend (String) -> Boolean)?,
        decide: (suspend (String) -> host.vorv.agent.ConsentDecision)?,
        decidePlan: (suspend (host.vorv.agent.ConsentRequest) -> host.vorv.agent.ConsentDecision)?,
    ): KernelApi.TaskResult? {
        val rateCounts = HashMap<String, Int>()
        val citations = mutableListOf<Citation>()
        var toolCalls = 0
        var lastOutput = ""
        for ((index, step) in procedure.steps.withIndex()) {
            val args = parseObject(step.argsJson)
            if (args == null) {
                demote(procedure, taskId, "procedure step ${step.tool} has invalid stored arguments")
                return null
            }
            val call = Llm.ToolCall(
                id = "reuse-${taskId.take(8)}-$index",
                name = step.tool,
                arguments = step.argsJson,
            )
            val outcome = toolExecutor.execute(
                request = call,
                taskId = taskId,
                iteration = 1,
                callIndex = toolCalls + 1,
                workspaceUri = workspaceUri,
                confirm = confirm,
                decide = decide,
                decidePlan = decidePlan,
                rateCounts = rateCounts,
                recordSkill = false,
            )
            val result = outcome.result
            if (!outcome.executed || result == null || !result.ok) {
                val reason = outcome.error ?: result?.error ?: "not executed"
                demote(procedure, taskId, "procedure step ${step.tool} failed: $reason")
                return null
            }
            toolCalls++
            lastOutput = result.output
            result.citation?.let { citations.add(it) }
        }
        val updated = skillLibrary?.recordUse(
            procedure = procedure,
            taskId = taskId,
            ok = true,
            reason = "reused verified procedure",
        )
        val verifiedBy = updated?.verifiedTaskId ?: procedure.verifiedTaskId
        val answer = buildString {
            append("Reused verified procedure '${procedure.name}' from task $verifiedBy.")
            if (lastOutput.isNotBlank()) append("\n").append(lastOutput.take(1000))
        }
        citations.add(Citation("exec", procedure.verifiedTaskId, "procedure verified by task ${procedure.verifiedTaskId}"))
        logEpisode(
            "procedure_reused",
            "${procedure.name} reused by task $taskId; verified by ${procedure.verifiedTaskId}",
            """{"procedureId":"${procedure.id}","verifiedTaskId":"${procedure.verifiedTaskId}"}""",
        )
        return KernelApi.TaskResult(
            ok = true,
            answer = answer,
            iterations = 1,
            citations = citations,
            toolCalls = toolCalls,
        )
    }

    private suspend fun demote(procedure: Procedure, taskId: String, reason: String) {
        try {
            skillLibrary?.recordUse(procedure, taskId, false, reason)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logEpisode("reasoning_error", "procedure demotion failed: ${e.message ?: e.javaClass.simpleName}")
        }
        logEpisode("procedure_demoted", "${procedure.name}: $reason")
    }

    private fun parseObject(raw: String): JsonObject? = try {
        val parsed = JsonParser.parseString(raw)
        if (parsed.isJsonObject) parsed.asJsonObject else null
    } catch (_: Exception) {
        null
    }

    private suspend fun logEpisode(kind: String, summary: String, details: String = "{}") {
        val sink = eventSink ?: return
        try {
            sink.logEpisode(kind, summary.take(200), details)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The episode log is bookkeeping; a failure must not break the task.
        }
    }
}
