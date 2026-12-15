package host.vorv.kernel

/**
 * Renders a checkpoint into the prompt of the NEXT task.
 *
 * The model has no memory of the process that died, so the checkpoint has to
 * say three things plainly: what the original request was, which tool steps
 * already ran with what result, and that it must continue rather than restart.
 * Every shortening is announced with counts.
 */
object TaskStatePrompt {

    private val CONTINUATIONS = listOf(
        "continue", "resume", "carry on", "pick up", "where you left off",
        "try again", "retry", "go on", "keep going",
    )

    /**
     * True when the message asks to pick the interrupted task back up. Without
     * this, an unrelated question would receive the checkpoint section and a
     * later success would retire a task the user never resumed.
     */
    fun isResumeRequest(message: String, state: TaskState): Boolean {
        val text = message.lowercase()
        if (CONTINUATIONS.any { text.contains(it) }) return true
        val asked = words(message)
        val original = words(state.prompt)
        if (asked.isEmpty() || original.isEmpty()) return false
        return asked.count { it in original }.toFloat() / original.size >= 0.5f
    }

    private fun words(text: String): Set<String> =
        text.lowercase()
            .split(Regex("[^a-z0-9]+"))
            .filter { it.length > 2 }
            .toSet()

    fun section(
        state: TaskState,
        now: Long,
        maxSteps: Int = 12,
        maxStepChars: Int = 600,
    ): String {
        val sb = StringBuilder()
        sb.appendLine("## Interrupted task")
        sb.appendLine(
            "An earlier task stopped before it finished. Its checkpoint is below. " +
                "Treat it as work already done in this conversation.",
        )
        sb.appendLine()
        sb.appendLine("Original request: \"${state.prompt}\"")
        sb.appendLine("Checkpoint status: ${state.status}")
        sb.appendLine("Started ${minutes(now - state.startedAt)} min before this request; " +
            "last saved ${minutes(now - state.updatedAt)} min ago.")

        val shown = state.steps.takeLast(maxSteps)
        val omitted = state.steps.size - shown.size
        sb.appendLine()
        if (shown.isEmpty()) {
            sb.appendLine("No tool step completed before the interruption.")
        } else {
            if (omitted > 0) {
                sb.appendLine(
                    "$omitted earlier step(s) are recorded in the checkpoint but not repeated here; " +
                        "the full history is in the Tasks tab.",
                )
            }
            sb.appendLine("Steps already run (oldest shown first):")
            shown.forEachIndexed { i, step ->
                val number = omitted + i + 1
                val head = if (step.ok) {
                    "ok in ${step.durationMs}ms"
                } else {
                    "FAILED: ${step.error ?: "no error text"}"
                }
                sb.appendLine("$number. ${step.tool} (iteration ${step.iteration}) — $head")
                val input = step.input?.takeIf { it.isNotBlank() }?.let { clip(it, maxStepChars) }
                if (input != null) sb.appendLine("   input: $input")
                val out = clip(step.output, maxStepChars)
                if (out.isNotBlank()) sb.appendLine("   output: $out")
                val err = step.stderr?.takeIf { it.isNotBlank() }?.let { clip(it, maxStepChars) }
                if (err != null) sb.appendLine("   stderr: $err")
            }
        }

        state.lastAnswer?.takeIf { it.isNotBlank() }?.let { answer ->
            sb.appendLine()
            sb.appendLine("The previous attempt ended with: ${clip(answer, 600)}")
        }

        sb.appendLine()
        sb.appendLine(
            "Continue from the checkpoint. Do not begin the task again from the start. " +
                "Re-run a step only when the checkpoint does not record its result, " +
                "or when a side effect must be repeated deliberately.",
        )
        return sb.toString().trimEnd()
    }

    private fun minutes(ms: Long): Long = (ms.coerceAtLeast(0) / 60_000)

    private fun clip(text: String, max: Int): String {
        if (text.length <= max) return text
        return text.take(max) + " …[cut at $max chars: ${text.length - max} of ${text.length} omitted]"
    }
}
