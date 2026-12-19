package host.vorv.reason

/** Text extraction into simple terms. No answers are stored here. */
data class ExtractedStatement(
    val term: Term,
    val negated: Boolean = false,
)

data class Extraction(
    val statements: List<ExtractedStatement> = emptyList(),
    val question: Atom? = null,
    val isCorrection: Boolean = false,
)

object Extract {
    private val CORRECTION_LEAD =
        Regex("^(?:no|nope|actually|correction|wrong|that'?s\\s+wrong|sorry)\\b[\\s,;:—-]*(.*)$", RegexOption.IGNORE_CASE)
    private val REMEMBER_LEAD =
        Regex("^(?:please\\s+)?(?:remember(?:\\s+that)?|don'?t\\s+forget(?:\\s+that)?|note\\s+that)\\b[\\s,;:]*(.*)$", RegexOption.IGNORE_CASE)
    private val SENTENCE_SPLIT = Regex("(?<=[.!?])\\s+")
    private val PARENTHETICAL = Regex("\\s*\\([^)]*\\)")
    private val SPACE_BEFORE_PUNCT = Regex("\\s+([.,!?;:])")

    private val WHERE = Regex(
        "^where\\s+(?:is|are|does|do)\\s+(.+?)(?:\\s+(?:kept|stored|located|placed|live|lives))?$",
        RegexOption.IGNORE_CASE,
    )
    private val WHO_OWNS = Regex("^who\\s+owns\\s+(.+)$", RegexOption.IGNORE_CASE)
    private val WHAT_DOES_CONTAIN =
        Regex("^what\\s+(?:does|do)\\s+(.+?)\\s+contain$", RegexOption.IGNORE_CASE)
    private val WHAT_DOES_NEED =
        Regex("^what\\s+(?:does|do)\\s+(.+?)\\s+need$", RegexOption.IGNORE_CASE)
    private val WHAT_DOES_LINK_TO =
        Regex("^what\\s+(?:does|do)\\s+(.+?)\\s+links?\\s+to$", RegexOption.IGNORE_CASE)
    private val WHAT_IS = Regex("^what(?:'s|\\s+is|\\s+are)\\s+(.+)$", RegexOption.IGNORE_CASE)
    private val IS_IN = Regex("^is\\s+(.+?)\\s+(?:in|inside|on|at)\\s+(.+)$", RegexOption.IGNORE_CASE)
    private val IS_A_QUESTION = Regex("^is\\s+(.+?)\\s+(?:a|an)\\s+(.+)$", RegexOption.IGNORE_CASE)

    private val NOT_BUT = Regex(
        "^(.+?)\\s+(?:is|are)\\s+not\\s+(?:(?:kept|stored|located|placed)\\s+)?(?:in\\s+|inside\\s+|on\\s+|at\\s+)?(.+?)\\s*,?\\s*but\\s+(?:in\\s+|inside\\s+|on\\s+|at\\s+|it'?s\\s+|they'?re\\s+|is\\s+|are\\s+)?(.+)$",
        RegexOption.IGNORE_CASE,
    )
    private val NEGATIVE_LOCATION = Regex(
        "^(.+?)\\s+(?:is|are)\\s+not\\s+(?:(?:kept|stored|located|placed)\\s+)?(?:in|inside|on|at|under|near)\\s+(.+)$",
        RegexOption.IGNORE_CASE,
    )
    private val NEGATIVE_IS = Regex("^(.+?)\\s+(?:is|are)\\s+not\\s+(.+)$", RegexOption.IGNORE_CASE)
    private val LOCATION = Regex(
        "^(.+?)\\s+(?:is|are)\\s+(?:(?:kept|stored|located|placed|left)\\s+)?(?:in|inside|on|at|under|near|inside\\s+of)\\s+(.+)$",
        RegexOption.IGNORE_CASE,
    )
    private val MOVED = Regex(
        "^(.+?)\\s+(?:moved|changed|switched|relocated|migrated)\\s+(?:to|into)\\s+(.+)$",
        RegexOption.IGNORE_CASE,
    )
    private val OWNS = Regex("^(.+?)\\s+owns\\s+(.+)$", RegexOption.IGNORE_CASE)
    private val CONTAINS = Regex("^(.+?)\\s+contains\\s+(.+)$", RegexOption.IGNORE_CASE)
    private val NEEDS = Regex("^(.+?)\\s+needs\\s+(.+)$", RegexOption.IGNORE_CASE)
    private val LINKS_TO = Regex("^(.+?)\\s+links?\\s+to\\s+(.+)$", RegexOption.IGNORE_CASE)
    private val PART_OF = Regex("^(.+?)\\s+(?:is\\s+)?part\\s+of\\s+(.+)$", RegexOption.IGNORE_CASE)
    private val IS_A = Regex("^(.+?)\\s+(?:is|are)\\s+(?:a|an)\\s+(.+)$", RegexOption.IGNORE_CASE)
    private val ALL_ARE = Regex("^all\\s+(.+?)\\s+are\\s+(.+)$", RegexOption.IGNORE_CASE)
    private val GENERIC_IS = Regex("^(.+?)\\s+(?:is|are|equals?)\\s+(.+)$", RegexOption.IGNORE_CASE)

    fun userMessage(text: String): Extraction {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return Extraction()
        if (looksLikeQuestion(trimmed)) {
            return Extraction(question = question(trimmed))
        }
        var correction = false
        val statements = mutableListOf<ExtractedStatement>()
        val sentences = trimmed.split(SENTENCE_SPLIT).map { it.trim() }.filter { it.isNotEmpty() }
        for (rawSentence in sentences) {
            var sentence = rawSentence
            val leadCorrection = CORRECTION_LEAD.matchEntire(sentence)
            if (leadCorrection != null) {
                correction = true
                sentence = leadCorrection.groupValues[1].trim()
                if (sentence.isEmpty()) continue
            }
            val leadRemember = REMEMBER_LEAD.matchEntire(sentence)
            if (leadRemember != null) {
                sentence = leadRemember.groupValues[1].trim()
                if (sentence.isEmpty()) continue
            }
            val parsed = parseStatement(sentence)
            if (parsed != null) {
                if (parsed.second) correction = true
                statements += parsed.first
            }
        }
        return Extraction(statements = statements, isCorrection = correction)
    }

    fun question(text: String): Atom? {
        val q = text.trim().trimEnd('.', '?', '!').trim()
        WHERE.matchEntire(q)?.let { m ->
            val subject = Term.normalizePart(m.groupValues[1])
            if (subject.isNotEmpty()) return Atom(subject, "located-in", "?where")
        }
        WHO_OWNS.matchEntire(q)?.let { m ->
            val obj = Term.normalizePart(m.groupValues[1])
            if (obj.isNotEmpty()) return Atom("?who", "owns", obj)
        }
        WHAT_DOES_CONTAIN.matchEntire(q)?.let { m ->
            val subj = Term.normalizePart(m.groupValues[1])
            if (subj.isNotEmpty()) return Atom(subj, "contains", "?what")
        }
        IS_IN.matchEntire(q)?.let { m ->
            val subj = Term.normalizePart(m.groupValues[1])
            val obj = Term.normalizePart(m.groupValues[2])
            if (subj.isNotEmpty() && obj.isNotEmpty()) return Atom(subj, "located-in", obj)
        }
        IS_A_QUESTION.matchEntire(q)?.let { m ->
            val subj = Term.normalizePart(m.groupValues[1])
            val obj = Term.normalizePart(singularize(m.groupValues[2]))
            if (subj.isNotEmpty() && obj.isNotEmpty()) return Atom(subj, "is-a", obj)
        }
        WHAT_DOES_NEED.matchEntire(q)?.let { m ->
            val subj = Term.normalizePart(m.groupValues[1])
            if (subj.isNotEmpty()) return Atom(subj, "needs", "?what")
        }
        WHAT_DOES_LINK_TO.matchEntire(q)?.let { m ->
            val subj = Term.normalizePart(m.groupValues[1])
            if (subj.isNotEmpty()) return Atom(subj, "links-to", "?what")
        }
        WHAT_IS.matchEntire(q)?.let { m ->
            val subj = Term.normalizePart(m.groupValues[1])
            if (subj.isNotEmpty()) return Atom(subj, "is", "?what")
        }
        return null
    }

    private fun looksLikeQuestion(text: String): Boolean {
        if (text.endsWith("?")) return true
        val first = text.trim().lowercase().substringBefore(' ')
        return first in setOf("where", "who", "what", "when", "why", "how", "is", "are", "does", "do", "can", "could", "will")
    }

    /** Returns the statements and whether the sentence itself marks a correction. */
    private fun parseStatement(input: String): Pair<List<ExtractedStatement>, Boolean>? {
        // The model often rewrites a statement with a trailing note in
        // parentheses, e.g. "moved to metal cabinet (no longer in crate)".
        // The note is commentary, not part of the object term.
        val sentence = input.trim()
            .replace(PARENTHETICAL, "")
            .replace(SPACE_BEFORE_PUNCT, "$1")
            .trim()
        val notBut = NOT_BUT.matchEntire(sentence)
        if (notBut != null) {
            val subject = notBut.groupValues[1]
            val oldValue = notBut.groupValues[2]
            val newValue = notBut.groupValues[3]
            val relation = if (Regex("\\b(in|inside|on|at)\\b", RegexOption.IGNORE_CASE).containsMatchIn(sentence)) {
                "located-in"
            } else {
                "is"
            }
            val oldTerm = Term.of(subject, relation, oldValue)
            val newTerm = Term.of(subject, relation, newValue)
            return Pair(
                listOf(
                    ExtractedStatement(oldTerm, negated = true),
                    ExtractedStatement(newTerm, negated = false),
                ),
                true,
            )
        }
        val negLoc = NEGATIVE_LOCATION.matchEntire(sentence)
        if (negLoc != null) {
            return Pair(
                listOf(ExtractedStatement(Term.of(negLoc.groupValues[1], "located-in", negLoc.groupValues[2]), negated = true)),
                false,
            )
        }
        val negIs = NEGATIVE_IS.matchEntire(sentence)
        if (negIs != null) {
            return Pair(
                listOf(ExtractedStatement(Term.of(negIs.groupValues[1], "is", negIs.groupValues[2]), negated = true)),
                false,
            )
        }
        val moved = MOVED.matchEntire(sentence)
        if (moved != null) {
            return Pair(
                listOf(ExtractedStatement(Term.of(moved.groupValues[1], "located-in", moved.groupValues[2]))),
                true,
            )
        }
        val loc = LOCATION.matchEntire(sentence)
        if (loc != null) {
            return Pair(
                listOf(ExtractedStatement(Term.of(loc.groupValues[1], "located-in", loc.groupValues[2]))),
                false,
            )
        }
        val owns = OWNS.matchEntire(sentence)
        if (owns != null) {
            return Pair(listOf(ExtractedStatement(Term.of(owns.groupValues[1], "owns", owns.groupValues[2]))), false)
        }
        val contains = CONTAINS.matchEntire(sentence)
        if (contains != null) {
            return Pair(listOf(ExtractedStatement(Term.of(contains.groupValues[1], "contains", contains.groupValues[2]))), false)
        }
        val needs = NEEDS.matchEntire(sentence)
        if (needs != null) {
            return Pair(listOf(ExtractedStatement(Term.of(needs.groupValues[1], "needs", needs.groupValues[2]))), false)
        }
        val links = LINKS_TO.matchEntire(sentence)
        if (links != null) {
            return Pair(listOf(ExtractedStatement(Term.of(links.groupValues[1], "links-to", links.groupValues[2]))), false)
        }
        val partOf = PART_OF.matchEntire(sentence)
        if (partOf != null) {
            return Pair(listOf(ExtractedStatement(Term.of(partOf.groupValues[1], "part-of", partOf.groupValues[2]))), false)
        }
        val allAre = ALL_ARE.matchEntire(sentence)
        if (allAre != null) {
            val subj = singularize(allAre.groupValues[1])
            val obj = singularize(allAre.groupValues[2])
            return Pair(listOf(ExtractedStatement(Term.of(subj, "is-a", obj))), false)
        }
        val isA = IS_A.matchEntire(sentence)
        if (isA != null) {
            val subj = isA.groupValues[1]
            val obj = singularize(isA.groupValues[2])
            return Pair(listOf(ExtractedStatement(Term.of(subj, "is-a", obj))), false)
        }
        val genericIs = GENERIC_IS.matchEntire(sentence)
        if (genericIs != null) {
            return Pair(listOf(ExtractedStatement(Term.of(genericIs.groupValues[1], "is", genericIs.groupValues[2]))), false)
        }
        return null
    }

    private fun singularize(raw: String): String {
        val value = raw.trim().trimEnd('.', '!', '?', ',', ';', ':')
        if (value.length <= 3) return value
        return when {
            value.endsWith("ies") -> value.dropLast(3) + "y"
            value.endsWith("ses") || value.endsWith("xes") || value.endsWith("zes") || value.endsWith("ches") || value.endsWith("shes") ->
                value.dropLast(2)
            value.endsWith("s") && !value.endsWith("ss") -> value.dropLast(1)
            else -> value
        }
    }
}
