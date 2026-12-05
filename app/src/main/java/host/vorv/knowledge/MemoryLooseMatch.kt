package host.vorv.knowledge

import host.vorv.data.entity.KnowledgeEntry

/**
 * Candidate generation for a question that shares no complete term set with
 * the sentence that answers it.
 *
 * The strict path is an AND over the query's words, so "who owns the key"
 * cannot match "Alice owns the bag." even though the question's verb is right
 * there. This fallback runs only after strict search returned nothing, and
 * keeps two rules that stop it from being a free-for-all:
 *
 *  - identifier-shaped words (a dot, a digit, a slash, a colon, an `@` or a
 *    hyphen) are REQUIRED as literals. A question about `old.keystore` must
 *    never be answered by a row that names `new.keystore`.
 *  - a row must share at least one informative (non-stopword) token,
 *    compared through a small suffix stem so "dependency" reaches "depends".
 *
 * A query that spells out a boolean operator (and / or / not / near) is left
 * to the strict path: the tool's contract is that every word is a literal, and
 * a loose expansion of "cats and dogs" would quietly change that meaning.
 */
object MemoryLooseMatch {

    private val IDENTIFIER = Regex("[A-Za-z0-9][A-Za-z0-9._/:@-]*[A-Za-z0-9]")
    private val OPERATOR_WORDS = setOf("and", "or", "not", "near")

    private val SUFFIXES = listOf(
        "ational", "iveness", "fulness", "ousness", "ization",
        "ency", "ancy", "ings", "ing", "ied", "ies", "ed", "es", "s",
    )

    /** True when the raw query contains an explicit boolean-operator word. */
    fun hasExplicitOperator(query: String): Boolean =
        query.split(Regex("[^A-Za-z]+")).any { it.lowercase() in OPERATOR_WORDS }

    /**
     * Rows sharing at least one informative query token, with every
     * identifier-shaped query word present literally. Empty when the query has
     * no informative token at all — "the of it" must not match everything.
     */
    fun candidates(entries: List<KnowledgeEntry>, query: String, limit: Int): List<KnowledgeEntry> {
        if (limit <= 0) return emptyList()
        val wanted = KnowledgeGraph.tokenize(query)
        if (wanted.isEmpty()) return emptyList()
        val required = requiredIdentifiers(query)
        val wantedStems = wanted.map { stem(it) }.toSet()
        return entries.asSequence()
            .filter { e ->
                val haystack = "${e.topic} ${e.content}".lowercase()
                required.all { haystack.contains(it) } &&
                    KnowledgeGraph.tokenize("${e.topic} ${e.content}").any { stem(it) in wantedStems }
            }
            .take(limit)
            .toList()
    }

    /** Identifier-shaped words from the raw query, lowercased and distinct. */
    fun requiredIdentifiers(query: String): List<String> =
        IDENTIFIER.findAll(query)
            .map { it.value.lowercase() }
            .filter { v -> v.any { c -> c.isDigit() || c in "._/:@-" } }
            .distinct()
            .toList()

    /**
     * A small deterministic suffix stem. It is deliberately not a language
     * model: it only has to make a question's word and a premise's inflection
     * meet (depends / dependency), and to leave short words alone.
     */
    fun stem(word: String): String {
        var w = word.lowercase()
        if (w.length < 4) return w
        for (s in SUFFIXES) {
            if (w.length - s.length >= 3 && w.endsWith(s)) {
                w = w.dropLast(s.length)
                break
            }
        }
        return w
    }
}
