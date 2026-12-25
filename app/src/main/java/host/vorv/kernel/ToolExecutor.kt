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

        val used = rateCounts.getOrDefault(request.name, 0)
        if (used >= tool.maxCallsPerTask) {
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

        val parsed = parseToolArguments(request.arguments)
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
        val input = parsed.asJsonObject
        val args = ToolCallValidator.coerce(tool, input)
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

        rateCounts[tool.name] = used + 1
        emit(TraceStep.ToolStart(iteration, tool.name, args))

        val tCtx = ToolContext(
            taskId = taskId,
            iteration = iteration,
            workspaceUri = workspaceUri,
            confirm = confirm,
            decide = decide,
            decidePlan = decidePlan,
        )
        val t0 = System.currentTimeMillis()
        val result = try {
            withTimeoutOrNull(tool.timeoutMs) { tool.run(args, tCtx) }
                ?: ToolResult(
                    ok = false,
                    output = "",
                    stderr = "",
                    error = "Tool '${tool.name}' timed out after ${tool.timeoutMs}ms " +
                        "(kernel-enforced wall-clock budget).",
                    durationMs = System.currentTimeMillis() - t0,
                )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult(
                ok = false,
                output = "",
                stderr = "",
                error = e.message,
                durationMs = System.currentTimeMillis() - t0,
            )
        }
        val actualMs = System.currentTimeMillis() - t0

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

        internal fun parseToolArguments(raw: String): com.google.gson.JsonElement? = try {
            val element = JsonParser.parseString(raw)
            if (element.isJsonObject) element else null
        } catch (_: Exception) {
            null
        }
    }
}
