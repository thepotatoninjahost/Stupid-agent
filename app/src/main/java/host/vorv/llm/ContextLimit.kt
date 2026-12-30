package host.vorv.llm

/**
 * What the provider said about the request it refused.
 *
 * The field failure this exists for: the phone said "The model cannot fit this
 * request on iteration 1: the prompt budget was 100000 tokens with 27 tools
 * rendered" — and the app never learned the number the provider itself gave.
 * vLLM (the engine NVIDIA serves) answers a too-long request with the real
 * numbers:
 *
 *   "This model's maximum context length is 262144 tokens. However, you
 *    requested 300000 tokens (40000 in the messages, 260000 in the completion).
 *    Please reduce the length of the messages."
 *
 * So the provider states the window it will accept. Reading it turns a dead
 * task into a smaller request that fits — which is the difference between
 * "the model cannot fit this request" and "here is the work, in pieces".
 *
 * The wording is matched loosely on purpose: NVIDIA, vLLM and OpenAI all say
 * it differently, and the app must not depend on one company's sentence. What
 * it must never do is GUESS a window: if the provider names no number, this
 * returns null and the app says plainly that it does not know.
 */
data class ContextLimit(
    /** The window the provider says it accepts, in tokens. */
    val maxContextTokens: Int,
    /** The size the provider says the request had, in tokens (null if unnamed). */
    val requestedTokens: Int? = null,
) {
    /**
     * The room left for the MESSAGES of one request: the window minus what
     * the request spends on something else — the tool schemas it renders and
     * the reply the model is allowed to write.
     *
     * A margin is kept back, because both numbers are estimates on our side
     * (chars ≈ 4 per token) while the provider's numbers are exact. Asking for
     * exactly the limit would land on the wrong side of it again.
     */
    fun roomForMessages(toolTokens: Int, outputTokens: Int): Int =
        maxContextTokens - toolTokens - outputTokens - SAFETY_MARGIN_TOKENS

    companion object {
        /** Kept back so an estimate that is a little short still fits. */
        const val SAFETY_MARGIN_TOKENS = 1_024

        private val MAX_CONTEXT = Regex(
            "maximum context length is ([\\d,]+) tokens?",
            RegexOption.IGNORE_CASE,
        )
        private val MAX_CONTEXT_ALT = Regex(
            "context length is ([\\d,]+) tokens?",
            RegexOption.IGNORE_CASE,
        )
        private val REQUESTED = Regex(
            "you requested ([\\d,]+) tokens?",
            RegexOption.IGNORE_CASE,
        )

        /** The window the provider named, or null when it named none. */
        fun parse(text: String?): ContextLimit? {
            if (text.isNullOrBlank()) return null
            val max = MAX_CONTEXT.find(text)?.groupValues?.get(1)?.replace(",", "")?.toIntOrNull()
                ?: MAX_CONTEXT_ALT.find(text)?.groupValues?.get(1)?.replace(",", "")?.toIntOrNull()
                ?: return null
            if (max <= 0) return null
            val asked = REQUESTED.find(text)?.groupValues?.get(1)?.replace(",", "")?.toIntOrNull()
            return ContextLimit(max, asked)
        }
    }
}
