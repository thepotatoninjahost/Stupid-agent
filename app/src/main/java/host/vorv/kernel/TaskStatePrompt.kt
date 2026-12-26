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

    /** Words that turn a "continue" into a refusal to continue. */
    private val REFUSALS = listOf(
        "stop", "don't", "dont", "do not", "not", "no", "never", "cancel",
        "quit", "abort", "forget", "leave",
    )

    private val QUESTION_OPENERS = setOf(
        "what", "why", "when", "where", "who", "whom", "whose", "how", "which",
        "can", "could", "should", "would", "is", "are", "was", "were", "do",
        "does", "did", "have", "has", "will", "tell", "explain", "describe",
    )

    /**
     * True when the message asks to pick the interrupted task back up. Without
     * this, an unrelated question would receive the checkpoint section and a
     * later success would retire a task the user never resumed.
     *
     * 2026-12-26, the owner's screenshot: he asked "when did you learn" and the
     * app answered with a permission dialog to search for WifiScanner.java —
     * the checkpoint of an earlier, derailed task whose prompt was that same
     * question. Three holes produced that, all closed here:
     *
     *  - a QUESTION was eligible on word-overlap alone. Without an explicit
     *    "continue", a question is answered, never used as a lever to restart
     *    old work.
     *  - "continue"/"try again" were matched by raw substring, so "stop, don't
     *    try again" CONTAINED "try again" and resumed the very task he was
     *    cancelling — the "no matter what I say, he keeps doing it" loop.
     *  - half of a short old prompt was enough, so "tell me what you learned"
     *    matched "when did you learn" and brought the old task back.
     */
    fun isResumeRequest(message: String, state: TaskState): Boolean {
        val text = message.trim()
        if (text.isEmpty()) return false
        val lower = text.lowercase()
        val phraseAt = CONTINUATIONS
            .map { phrase -> phraseIndex(lower, phrase) }
            .filter { it >= 0 }
            .minOrNull()
        if (phraseAt != null) {
            // A refusal before the request wins: "don't try again" is not a retry.
            val refusedFirst = REFUSALS.any { word ->
                val at = phraseIndex(lower, word)
                at >= 0 && at < phraseAt
            }
            return !refusedFirst
        }
        // No explicit request to continue. A question is answered, not resumed,
        // and a message that opens with a refusal ends the offer.
        if (isQuestion(text)) return false
        if (startsWithRefusal(lower)) return false
        // A checkpoint whose own request was only a question has no real work
        // to resume: repeating it is another question, not a resumption. (An
        // explicit "continue" above still resumes a question-shaped request
        // such as "can you build the APK?" that was genuinely interrupted.)
        if (isQuestion(state.prompt)) return false
        val asked = words(text)
        val original = words(state.prompt)
        if (asked.isEmpty() || original.isEmpty()) return false
        // Fuzzy match only for a near-verbatim repeat of the same job: at least
        // three shared words and three quarters of the old prompt.
        val shared = asked.count { it in original }
        return shared >= 3 && shared.toFloat() / original.size >= 0.75f
    }

    private fun isQuestion(text: String): Boolean {
        if (text.endsWith("?")) return true
        val first = text.lowercase().trimStart().substringBefore(' ').trim(',', '.', '!')
        return first in QUESTION_OPENERS
    }

    private fun startsWithRefusal(lower: String): Boolean {
        val first = lower.trimStart().takeWhile { it.isLetter() || it == '\'' }
        return REFUSALS.any { it == first || lower.trimStart().startsWith("$it ") }
    }

    /** Whole-word/phrase match, so "discontinue" does not contain "continue". */
    private fun phraseIndex(haystack: String, phrase: String): Int {
        val regex = Regex("(?<![a-z0-9])" + Regex.escape(phrase) + "(?![a-z0-9])")
        return regex.find(haystack)?.range?.first ?: -1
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
