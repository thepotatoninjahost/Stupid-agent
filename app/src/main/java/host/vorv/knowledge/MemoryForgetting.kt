package host.vorv.knowledge

/**
 * Detects an explicit request to forget a memory.
 *
 * Narrow by design, like [MemoryCorrections]: it fires only on an imperative
 * "forget ..." at the start of the message and names the statement to retire.
 * It does not fire on "I forgot ...", on "don't forget ..." (that asks the
 * agent to remember), or on a question ("did you forget ...?"). A parsed
 * request is never learned as a fact: the caller retires what it names and
 * returns without running the extractor.
 *
 * Forgetting is not supersession: there is no replacement value. Following the
 * distinction memory systems make between expiry and an explicit forget
 * (SurrealDB Agent Memory: expired memory is withheld from reads but remains
 * in storage for audit; Microsoft's lifecycle guidance: loss of retrieval
 * eligibility, record kept), the row is retained and excluded from retrieval.
 * Nothing is deleted here, and no derivative is rewritten.
 */
object MemoryForgetting {

    /** The statement the operator asked to retire, in their own words. */
    data class Request(val statement: String)

    private val LEAD = Regex(
        """^\s*(?:please\s+)?forget\s+(?:that\s+|about\s+)?(.+)$""",
        RegexOption.IGNORE_CASE,
    )

    /** "forget it" names nothing that can be resolved to a stored row. */
    private val UNRESOLVABLE = Regex(
        """^(?:it|this|that|them|everything|anything|all\s+of\s+(?:it|this|that|them))$""",
        RegexOption.IGNORE_CASE,
    )

    /** Returns null for anything that is not an explicit forget request. */
    fun parse(text: String): Request? {
        val trimmed = text.trim().trimEnd('.', '!', ';', ',')
        if (trimmed.endsWith("?")) return null
        val m = LEAD.find(trimmed) ?: return null
        val statement = m.groupValues[1].trim().trimEnd('.', '!', ';', ',')
        if (statement.length < 8) return null
        if (UNRESOLVABLE.matches(statement)) return null
        return Request(statement)
    }
}
