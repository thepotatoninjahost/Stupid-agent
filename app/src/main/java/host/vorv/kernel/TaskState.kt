package host.vorv.kernel

/**
 * A durable checkpoint of one task.
 *
 * The kernel keeps its working memory in RAM: iterations, tool inputs and tool
 * outputs live in local variables that die with the process. A long build that
 * is interrupted at iteration 12 leaves a chat message, a DB task row and a
 * tool ledger, but nothing that says "these steps are done, continue from
 * here". This object is that missing state, written after every tool call.
 *
 * It stores the real output of each step (bounded with a LABELED cut — never a
 * silent one), because a resume that cannot see what the last command printed
 * has to re-run it and may repeat a side effect.
 */
data class TaskState(
    val taskId: String,
    val prompt: String,
    val startedAt: Long,
    val updatedAt: Long,
    val status: String = RUNNING,
    val steps: List<Step> = emptyList(),
    /** The last answer/error, when an attempt ended without success. */
    val lastAnswer: String? = null,
) {
    data class Step(
        val iteration: Int,
        val tool: String,
        val ok: Boolean,
        val output: String,
        val stderr: String? = null,
        val error: String? = null,
        val durationMs: Long = 0,
        val ts: Long = 0,
        /** The bounded call arguments, so resume can see WHAT was run. */
        val input: String? = null,
    )

    fun withStep(step: Step, now: Long): TaskState =
        copy(steps = steps + step, updatedAt = now)

    companion object {
        const val RUNNING = "running"
        const val INTERRUPTED = "interrupted"
        const val FAILED = "failed"
        const val COMPLETED = "completed"

        /** Per-output cap. The cut is always announced with exact counts. */
        const val MAX_STEP_CHARS = 8_000

        /** Per-input cap for resume checkpoints. */
        const val MAX_INPUT_CHARS = 2_000

        /**
         * Cuts [text] to [max] characters and states how many were removed.
         * A cut string is never presented as the whole output.
         */
        fun bounded(text: String, max: Int = MAX_STEP_CHARS): String {
            if (text.length <= max) return text
            val omitted = text.length - max
            return text.take(max) +
                "\n…[step output cut at $max chars: $omitted of ${text.length} chars omitted]"
        }
    }
}
