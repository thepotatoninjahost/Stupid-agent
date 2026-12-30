package host.vorv.llm

/**
 * What a request really costs.
 *
 * The old accounting counted the MESSAGES and nothing else, so an app that
 * rendered 27 tool schemas into every request believed it had its whole
 * window for the conversation. The tool schemas are part of the prompt the
 * provider sees: they are tokenised with it, and they take room from the
 * same context window. A budget that ignores them is a budget that is wrong
 * by the size of the roster — and the phone showed exactly that: "the prompt
 * budget was 100000 tokens with 27 tools rendered", and then the request was
 * refused.
 *
 * Everything here is an ESTIMATE (chars ≈ 4 per token, the same conservative
 * rule the kernel's compaction uses). It is not a tokenizer: the point is
 * that the number the app reasons with is built from the request it is
 * really about to send, not from a flat constant.
 */
object PromptBudget {
    /** chars ≈ 4 per token — a conservative estimate (same rule as the kernel's). */
    const val CHARS_PER_TOKEN = 4

    /**
     * The tokens the tool schemas of one call cost the provider.
     *
     * Every schema is rendered as JSON — name, description, parameters — and
     * the provider tokenises that JSON with the rest of the prompt. The
     * estimate uses the same 4-chars-per-token rule as the history, so the
     * two numbers can be added without double counting.
     */
    fun toolTokens(tools: List<Llm.ToolSpec>): Int {
        if (tools.isEmpty()) return 0
        val chars = tools.sumOf { spec ->
            spec.name.length +
                spec.description.length +
                spec.parameters.toString().length
        }
        return (chars + CHARS_PER_TOKEN - 1) / CHARS_PER_TOKEN
    }

    /**
     * The tokens one message list costs: its text plus the arguments of the
     * tool calls it carries (the arguments are sent as text too).
     */
    fun messageTokens(messages: List<Llm.Message>): Int {
        val chars = messages.sumOf { m ->
            m.content.length + m.toolCalls.sumOf { it.arguments.length + it.name.length }
        }
        return (chars + CHARS_PER_TOKEN - 1) / CHARS_PER_TOKEN
    }
}
