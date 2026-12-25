package host.vorv.reason

import java.util.Locale

/**
 * A canonical subject-relation-object term. Normalisation removes case,
 * surrounding punctuation, and leading articles or possessives, so
 * "The Spare Key" and "my spare key" are one term.
 */
data class Term(
    val subject: String,
    val relation: String,
    val objectValue: String,
) {
    val key: String get() = "$subject|$relation|$objectValue"

    companion object {
        private val LEADING = Regex("^(?:the|a|an|my|our|your|his|her|their|its)\\s+", RegexOption.IGNORE_CASE)
        private val SPACES = Regex("\\s+")

        fun normalizePart(raw: String): String {
            var s = raw.trim()
                .trim('"', '\'', '`', '.', ',', ';', ':', '!', '?')
                .lowercase(Locale.ROOT)
                .replace(SPACES, " ")
            while (true) {
                val next = LEADING.replaceFirst(s, "").trim()
                if (next == s) break
                s = next
            }
            return s.trim().trim('"', '\'', '`', '.', ',', ';', ':', '!', '?')
        }

        fun normalizeRelation(raw: String): String =
            raw.trim().lowercase(Locale.ROOT)
                .replace(SPACES, "-")
                .trim('-')

        fun of(subject: String, relation: String, objectValue: String): Term =
            Term(normalizePart(subject), normalizeRelation(relation), normalizePart(objectValue))
    }
}

/** One belief row: term + current truth + every evidence row that produced it. */
data class Belief(
    val term: Term,
    val truth: Truth = Truth(),
    val evidence: List<Evidence> = emptyList(),
    val updatedAt: Long = System.currentTimeMillis(),
    val salience: Float = 0.8f,
    val accessCount: Int = 0,
    val lastAccessedAt: Long = updatedAt,
) {
    val key: String get() = term.key

    /** True when negative evidence outnumbers positive evidence. */
    val negated: Boolean get() = truth.negative > truth.positive

    val isContradictory: Boolean get() = truth.isContradictory

    val isKnown: Boolean
        get() = truth.total > 0.0 &&
            truth.confidence >= Truth.ANSWER_THRESHOLD &&
            (!truth.isContradictory || truth.frequency > 0.5)

    fun activeEvidence(): List<Evidence> = evidence.filter { it.retractedAt == null }

    fun evidenceIds(): List<String> = activeEvidence().map { it.id }

    fun citationRef(): String =
        activeEvidence().lastOrNull { !it.negated }?.citationRef
            ?: activeEvidence().lastOrNull()?.citationRef
            ?: activeEvidence().lastOrNull()?.id
            ?: key

    fun withEvidence(evidenceRow: Evidence): Belief =
        copy(evidence = evidence + evidenceRow, updatedAt = evidenceRow.at, lastAccessedAt = evidenceRow.at)

    fun withTruth(value: Truth): Belief = copy(truth = value)
}
