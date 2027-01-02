package host.vorv.kernel

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import host.vorv.data.entity.ToolCall
import host.vorv.llm.Llm
import host.vorv.reason.SkillLibrary
import host.vorv.tools.Tool
import host.vorv.tools.ToolContext
import host.vorv.tools.ToolResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/**
 * Shared tool dispatch for both kernels (docs/PLAN-REASONING-CORE.md §6):
 * schema coercion and validation, per-tool rate limits, wall-clock timeout,
 * full-output persistence, tool-call logging, citation capture, skill
 * recording, and the tool message fed back to the model.
 *
 * CognitiveKernel and ReasoningKernel use this same class, so a patch or a
 * direct controller call cannot silently differ in safety checks.
 */
class ToolExecutor(
    private val tools: List<Tool>,
    private val eventSink: KernelEventSink,
    private val outputDir: File,
    private val skillLibrary: SkillLibrary? = null,
) {
    enum class Kind { EXECUTED, UNKNOWN_TOOL, RATE_LIMITED, INVALID_ARGUMENTS }

    data class Outcome(
        val kind: Kind,
        val toolName: String,
        val toolMessage: Llm.Message,
        val args: JsonObject? = null,
        val result: ToolResult? = null,
        val preview: String? = null,
        val outputFilePath: String? = null,
        val durationMs: Long = 0L,
        val error: String? = null,
        /**
         * 0.9.91: true when the OWNER decided this call, not the tool.
         *
         * A refused delete, a dialog nobody answered and an action Vorv could
         * not explain are not the model's failure, and counting them as one
         * made the kernel blame the model for the owner's own answer.
         */
        val ownerRefused: Boolean = false,
    ) {
        val executed: Boolean get() = kind == Kind.EXECUTED
    }

    private val toolMap: Map<String, Tool> = tools.associateBy { it.name }

    suspend fun execute(
        request: Llm.ToolCall,
        taskId: String,
        iteration: Int,
        callIndex: Int,
        workspaceUri: String?,
        confirm: (suspend (String) -> Boolean)? = null,
        decide: (suspend (String) -> host.vorv.agent.ConsentDecision)? = null,
        decidePlan: (suspend (host.vorv.agent.ConsentRequest) -> host.vorv.agent.ConsentDecision)? = null,
        rateCounts: MutableMap<String, Int> = HashMap(),
        recordSkill: Boolean = true,
        emit: suspend (TraceStep) -> Unit = {},
    ): Outcome {
        val tool = toolMap[request.name]
        if (tool == null) {
            val errMsg = "Unknown tool: ${request.name}"
            emit(TraceStep.Error(errMsg))
            return Outcome(
                kind = Kind.UNKNOWN_TOOL,
                toolName = request.name,
                toolMessage = errorMessage(request, errMsg),
                error = errMsg,
            )
        }

        val parsed = parseToolArguments(request.arguments)
        val input = parsed?.asJsonObject

        // 0.9.96: a read-only call does not spend the tool's per-task budget.
        // The budget exists to stop a model repeating a MUTATING call; a read
        // that changed nothing was charged against it anyway, so the owner saw
        // "self_update already called 3 times this task (max 3)" after a single
        // read and the install that follows never ran.
        val exempt = input != null && tool.exemptFromRateLimit(input)
        val used = rateCounts.getOrDefault(request.name, 0)
        if (!exempt && used >= tool.maxCallsPerTask) {
            val errMsg = "Rate limit: '${tool.name}' already called $used times this task " +
                "(max ${tool.maxCallsPerTask}). Stop repeating it."
            emit(TraceStep.Error(errMsg))
            return Outcome(
                kind = Kind.RATE_LIMITED,
                toolName = tool.name,
                toolMessage = errorMessage(request, errMsg),
                error = errMsg,
            )
        }

        if (parsed == null) {
            val got = request.arguments.trim().take(160).ifBlank { "(empty)" }
            val errMsg = "Invalid arguments for tool '${tool.name}': " +
                "the arguments must be a JSON object, but got: $got. " +
                "Nothing was executed. Fix the JSON arguments and call '${tool.name}' again."
            emit(TraceStep.Error(errMsg))
            return Outcome(
                kind = Kind.INVALID_ARGUMENTS,
                toolName = tool.name,
                toolMessage = errorMessage(request, errMsg),
                error = errMsg,
            )
        }
        val args = ToolCallValidator.coerce(tool, input ?: JsonObject())
        val validationError = ToolCallValidator.validate(tool, args)
        if (validationError != null) {
            emit(TraceStep.Error(validationError))
            return Outcome(
                kind = Kind.INVALID_ARGUMENTS,
                toolName = tool.name,
                toolMessage = errorMessage(request, validationError),
                args = args,
                error = validationError,
            )
        }

        if (!exempt) {
            rateCounts[tool.name] = used + 1
        }
        emit(TraceStep.ToolStart(iteration, tool.name, args))

        // 0.9.91: the consent bridge is WRAPPED, so the executor knows what the
        // owner decided without every tool having to say so. The owner's own
        // answer is not the model's failure.
        var consentOutcome: host.vorv.agent.ConsentDecision? = null
        val wrappedDecidePlan: (suspend (host.vorv.agent.ConsentRequest) -> host.vorv.agent.ConsentDecision)? =
            decidePlan?.let { bridge ->
                { request ->
                    bridge(request).also { consentOutcome = it }
                }
            }
        val wrappedDecide: (suspend (String) -> host.vorv.agent.ConsentDecision)? =
            decide?.let { bridge ->
                { message ->
                    bridge(message).also { consentOutcome = it }
                }
            }
        val wrappedConfirm: (suspend (String) -> Boolean)? =
            confirm?.let { bridge ->
                { message ->
                    bridge(message).also { allowed ->
                        consentOutcome = if (allowed) {
                            host.vorv.agent.ConsentDecision.ALLOWED
                        } else {
                            host.vorv.agent.ConsentDecision.DENIED
                        }
                    }
                }
            }

        val tCtx = ToolContext(
            taskId = taskId,
            iteration = iteration,
            workspaceUri = workspaceUri,
            confirm = wrappedConfirm,
            decide = wrappedDecide,
            decidePlan = wrappedDecidePlan,
        )
        val t0 = System.currentTimeMillis()
        // 0.9.91: a tool that waits for the owner must not be cut off by the
        // SAME wall that ends the consent dialog. Both used to be 60 s, and
        // the tool's timeout fired first — so the owner saw "timed out after
        // 60000ms" instead of the honest "nobody answered the dialog". When a
        // consent bridge is present, the tool's budget gets the consent window
        // plus a margin.
        val budgetMs = budgetMsFor(
            toolTimeoutMs = tool.timeoutMs,
            hasConsentBridge = wrappedDecidePlan != null || wrappedDecide != null || wrappedConfirm != null,
        )
        val result = try {
            withTimeoutOrNull(budgetMs) { tool.run(args, tCtx) }
                ?: ToolResult(
                    ok = false,
                    output = "",
                    stderr = "",
                    error = "Tool '${tool.name}' timed out after ${budgetMs}ms " +
                        "(kernel-enforced wall-clock budget).",
                    durationMs = System.currentTimeMillis() - t0,
                )
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            // 0.9.91: a tool that ran out of time INSIDE its own run() (the
            // browser's 15 s JavaScript wait, a slow socket) must not cancel
            // the whole task. A TimeoutCancellationException is a
            // CancellationException, so it used to reach the kernel's
            // "the owner pressed STOP" handler — and the task was reported as
            // stopped by the owner when nobody stopped it. A timeout is now
            // an honest tool failure with its own reason.
            ToolResult(
                ok = false,
                output = "",
                stderr = "",
                error = "Tool '${tool.name}' timed out: ${e.message ?: "it ran out of time"}",
                durationMs = System.currentTimeMillis() - t0,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 0.9.91: `e.message` is null for plenty of exceptions, so the
            // tool result used to say "error: null" — the worst possible
            // failure report. The exception's own message is kept when it has
            // one, and its TYPE stands in when it does not.
            ToolResult(
                ok = false,
                output = "",
                stderr = "",
                error = host.vorv.tools.FailureReason.detail(e),
                durationMs = System.currentTimeMillis() - t0,
            )
        }
        val actualMs = System.currentTimeMillis() - t0
        val ownerRefused = when (consentOutcome) {
            host.vorv.agent.ConsentDecision.DENIED,
            host.vorv.agent.ConsentDecision.NO_ANSWER,
            host.vorv.agent.ConsentDecision.UNEXPLAINED,
            -> true
            else -> false
        }

        val (preview, outputFilePath) = persistFullOutput(
            taskId, iteration, tool.name, result.output, callIndex,
        )
        eventSink.insertToolCall(
            ToolCall(
                taskId = taskId,
                iteration = iteration,
                toolName = tool.name,
                inputJson = args.toString(),
                outputJson = preview,
                exitCode = result.exitCode,
                durationMs = actualMs,
                errorMessage = result.error,
                outputFilePath = outputFilePath,
            ),
        )
        eventSink.recordSkillResult(tool.name, result.ok)
        if (recordSkill) {
            skillLibrary?.recordToolStep(
                taskId = taskId,
                tool = tool.name,
                argsJson = args.toString(),
                ok = result.ok,
                fingerprint = SkillLibrary.toolFingerprint(tool),
            )
        }

        val outputCut = result.output.length > LLM_VISIBLE_TOOL_OUTPUT_CHARS
        val stderrCut = result.stderr.length > STDERR_VISIBLE_CHARS
        val toolResultJson = JsonObject().apply {
            addProperty("ok", result.ok)
            addProperty("output", preview)
            if (outputCut) {
                addProperty("output_truncated", true)
                addProperty("output_chars", result.output.length)
                outputFilePath?.let { addProperty("output_path", it) }
            }
            if (result.error != null) addProperty("error", result.error)
            if (result.stderr.isNotBlank()) {
                addProperty(
                    "stderr",
                    if (stderrCut) {
                        result.stderr.take(STDERR_VISIBLE_CHARS) +
                            "…(truncated at $STDERR_VISIBLE_CHARS chars; " +
                            "full stderr was ${result.stderr.length} chars)"
                    } else {
                        result.stderr
                    },
                )
                if (stderrCut) addProperty("stderr_truncated", true)
            }
            if (result.citation != null) add("citation", JsonObject().apply {
                addProperty("type", result.citation.type)
                addProperty("ref", result.citation.ref)
                addProperty("label", result.citation.label)
            })
        }
        val toolMessage = Llm.Message("tool", toolResultJson.toString(), toolCallId = request.id)
        emit(TraceStep.ToolEnd(iteration, tool.name, result))
        return Outcome(
            kind = Kind.EXECUTED,
            toolName = tool.name,
            toolMessage = toolMessage,
            args = args,
            result = result,
            preview = preview,
            outputFilePath = outputFilePath,
            durationMs = actualMs,
            error = result.error,
            ownerRefused = ownerRefused,
        )
    }

    private fun errorMessage(request: Llm.ToolCall, message: String): Llm.Message = Llm.Message(
        "tool",
        JsonObject().apply { addProperty("error", message) }.toString(),
        toolCallId = request.id,
    )

    /**
     * Writes the full text to outputDir/<taskId>/<iteration>_<callIndex>_<tool>.txt
     * when the output exceeds the preview budget. A write failure never eats
     * the tool result.
     */
    internal fun persistFullOutput(
        taskId: String,
        iteration: Int,
        toolName: String,
        output: String,
        callIndex: Int,
    ): Pair<String, String?> {
        if (output.length <= OUTPUT_PREVIEW_CHARS) return output to null
        return try {
            val safeTool = toolName.replace(Regex("[^A-Za-z0-9_-]"), "_")
            val taskDir = File(outputDir, taskId)
            taskDir.mkdirs()
            val f = File(taskDir, "${iteration}_${callIndex}_$safeTool.txt")
            f.writeText(output)
            output.take(OUTPUT_PREVIEW_CHARS) to f.absolutePath
        } catch (_: Exception) {
            output.take(OUTPUT_PREVIEW_CHARS) to null
        }
    }

    companion object {
        const val OUTPUT_PREVIEW_CHARS = 2000
        const val LLM_VISIBLE_TOOL_OUTPUT_CHARS = 2000
        const val STDERR_VISIBLE_CHARS = 500

        /**
         * How long a consent dialog may stay open, and the margin the tool's
         * own budget gets on top of it.
         *
         * The consent gate answers with "nobody answered" after its own
         * window. A tool whose wall is the SAME length is cut off by the
         * kernel first, and the owner is told the tool timed out — which is
         * not what happened. The tool's budget is therefore always longer
         * than the dialog's.
         */
        const val CONSENT_WINDOW_MS = 60_000L
        const val CONSENT_MARGIN_MS = 15_000L

        /**
         * The wall-clock budget one tool call gets.
         *
         * A tool that waits for the owner must not be cut off by the SAME
         * wall that ends the consent dialog. Both used to be 60 s, and the
         * tool's timeout fired first — so the owner saw "timed out after
         * 60000ms" instead of the honest "nobody answered the dialog".
         *
         * With a consent bridge present the tool's budget is therefore
         * always longer than the dialog's window.
         */
        internal fun budgetMsFor(toolTimeoutMs: Long, hasConsentBridge: Boolean): Long =
            if (hasConsentBridge) {
                maxOf(toolTimeoutMs, CONSENT_WINDOW_MS + CONSENT_MARGIN_MS)
            } else {
                toolTimeoutMs
            }

        internal fun parseToolArguments(raw: String): com.google.gson.JsonElement? = try {
            val element = JsonParser.parseString(raw)
            if (element.isJsonObject) element else null
        } catch (_: Exception) {
            null
        }
    }
}
