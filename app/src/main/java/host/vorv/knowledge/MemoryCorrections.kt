package host.vorv.knowledge

/**
 * Detects an explicit correction in the operator's own words.
 *
 * This is deliberately narrow. It fires only when the message carries a
 * correction marker ("no", "actually", "correction", "wrong") and then states
 * the corrected value in one of a few ordinary shapes:
 *
 *   "No — the deployment key moved to new.keystore"
 *   "Actually, the porch light timer is 8:15pm"
 *   "Correction: the version is 0.9.37, not 0.9.36"
 *   "The version is not 0.9.36, but 0.9.37"
 *   "Use new.keystore instead of old.keystore"
 *
 * An agreement ("No, that is wrong") is not a correction: it names no new
 * value, so it must not become a fact.
 *
 * It never invents a correction from ordinary prose, and it never treats a
 * question as one. The caller decides whether a matching memory exists; this
 * object only parses what the operator actually wrote.
 */
object MemoryCorrections {

    /** One corrected statement, ready for the knowledge store. */
    data class Correction(
        /** Short topic label, built from the corrected sentence. */
        val topic: String,
        /** The corrected statement as a full sentence. */
        val content: String,
        /** Words that identify the memory being corrected. */
        val targetQuery: String,
        /** The replaced value when the operator named it, e.g. "0.9.36". */
        val oldValue: String? = null,
    )

    private val LEAD = Regex(
        """^\s*(?:no|nope|actually|correction|wrong|that'?s wrong)\s*[,;:—-]?\s*(.+)$""",
        RegexOption.IGNORE_CASE,
    )

    private val TRAILING_NOT = Regex(
        """^(.+?)\s*,\s*not\s+(.+)$""",
        RegexOption.IGNORE_CASE,
    )

    private val NOT_BUT = Regex(
        """^(.+?)\s+(?:is|are)\s+not\s+(.+?)\s*,?\s+(?:but|it'?s|they'?re|it is|they are)\s+(.+)$""",
        RegexOption.IGNORE_CASE,
    )

    private val MOVED = Regex(
        """^(.+?)\s+(?:has\s+|have\s+)?(?:moved|changed|switched)\s+(?:to|into)\s+(.+)$""",
        RegexOption.IGNORE_CASE,
    )

    private val NOW = Regex(
        """^(.+?)\s+(?:is|are)\s+now\s+(.+)$""",
        RegexOption.IGNORE_CASE,
    )

    private val INSTEAD = Regex(
        """^(?:use\s+)?(.+?)\s+instead\s+of\s+(.+)$""",
        RegexOption.IGNORE_CASE,
    )

    private val IS = Regex(
        """^(.+?)\s+(?:is|are)\s+(.+)$""",
        RegexOption.IGNORE_CASE,
    )

    /** A value starting with a verb is a clause, not a corrected value. */
    private val CLAUSE_VERB = Regex(
        """^(?:take|takes|took|has|have|had|run|runs|ran|work|works|worked|need|needs|needed|use|uses|used|do|does|did|will|would|can|could|should)\b""",
        RegexOption.IGNORE_CASE,
    )

    /** Concrete values contain a digit or an identifier character. */
    private val CONCRETE = Regex("""[\d./:_@-]""")

    /** A subject that opens with a question word is a question, not a statement. */
    private val QUESTION_SUBJECT = Regex(
        """^(?:where|what|when|who|whom|whose|why|how|which|is|are|was|were|am|do|does|did|can|could|will|would|should|shall|may|might|must|have|has|had)\b""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * True when [text] is a question: it ends with '?' once trailing sentence
     * stops are removed ("Where is my kayak stored?." included). A question is
     * never a stored fact and must never be recalled or shown as one.
     */
    fun looksLikeQuestion(text: String): Boolean =
        text.trim().trimEnd('.', '!', ' ', '\n').endsWith("?")

    /**
     * "No, that is wrong" agrees or disagrees; it states no new value. The
     * pattern anchors on a bare pronoun subject so "the deployment key is
     * wrong" (a real correction) is still accepted.
     */
    private val EVALUATIVE = Regex(
        """^(?:that|this|it|you|i|we|they)\b.*\b(?:wrong|right|correct|sure|true|false|fine|good|bad|ok|okay)\b""",
        RegexOption.IGNORE_CASE,
    )

    /** Returns null for anything that is not an explicit correction. */
    fun parse(text: String): Correction? {
        val trimmed = text.trim().trimEnd('.', '!', ';')
        // The doc's promise: a question is never a correction. "No, where is
        // my kayak stored?" used to parse as the fact "Where is my kayak
        // stored." (topic "kayak-stored") because the IS pattern read
        // "where" as the subject and "my kayak stored" as the value. That
        // fake note then matched every word of the real question and outranks
        // the real fact in memory_recall.
        if (looksLikeQuestion(trimmed)) return null
        val lead = LEAD.find(trimmed)
        if (lead == null) {
            // "use <new> instead of <old>" is explicit without an opener.
            INSTEAD.find(trimmed)?.let { m -> return buildInstead(m.groupValues[1], m.groupValues[2]) }
            // "The port is not 8080, but 9090" is explicit too, but only when
            // a named value is concrete; "it is not ready, but soon" is prose.
            val m = NOT_BUT.find(trimmed) ?: return null
            val oldValue = m.groupValues[2].trim()
            val newValue = m.groupValues[3].trim()
            if (!CONCRETE.containsMatchIn(oldValue) && !CONCRETE.containsMatchIn(newValue)) return null
            return build(m.groupValues[1], newValue, oldValue)
        }
        val body = lead.groupValues[1].trim()
        if (body.length < 8) return null
        if (EVALUATIVE.containsMatchIn(body)) return null

        var core = body
        var old: String? = null
        TRAILING_NOT.find(body)?.let { m ->
            core = m.groupValues[1].trim()
            old = m.groupValues[2].trim().trimEnd('.', '!')
        }

        NOT_BUT.find(core)?.let { m ->
            return build(m.groupValues[1], m.groupValues[3], old ?: m.groupValues[2])
        }
        MOVED.find(core)?.let { m ->
            return build(m.groupValues[1], m.groupValues[2], old)
        }
        NOW.find(core)?.let { m ->
            return build(m.groupValues[1], m.groupValues[2], old)
        }
        INSTEAD.find(core)?.let { m ->
            // "use <new> instead of <old>" names the new value first.
            return buildInstead(m.groupValues[1], m.groupValues[2])
        }
        IS.find(core)?.let { m ->
            val subject = m.groupValues[1].trim()
            val value = m.groupValues[2].trim()
            if (value.length > 80) return null
            if (CLAUSE_VERB.containsMatchIn(value)) return null
            return build(subject, value, old)
        }
        return null
    }

    /**
     * "Use new.keystore instead of old.keystore" is an instruction, not an
     * "X is Y" statement, so its content keeps the operator's shape.
     */
    private fun buildInstead(newRaw: String, oldRaw: String): Correction? {
        val newValue = newRaw.trim().trim(',', ';', ':')
        val oldValue = oldRaw.trim().trim(',', ';', ':')
        if (newValue.isBlank() || oldValue.isBlank()) return null
        val content = "Use $newValue instead of $oldValue."
        return Correction(
            topic = MemoryExtractor.topicFrom(content),
            content = content,
            targetQuery = oldValue,
            oldValue = oldValue,
        )
    }

    private fun build(subjectRaw: String, valueRaw: String, old: String?): Correction? {
        val subject = subjectRaw
            .trim()
            .trim(',', ';', ':')
            .replace(Regex("\\s+"), " ")
        val value = valueRaw
            .trim()
            .trim(',', ';', ':')
            .trimEnd('.', '!')
        if (subject.length < 2 || value.isBlank()) return null
        if (QUESTION_SUBJECT.containsMatchIn(subject)) return null
        if (value.startsWith("not ", ignoreCase = true)) return null

        val sentence = "${subject.replaceFirstChar { it.uppercase() }} is $value."
        val target = subject
            .replace(Regex("(?i)^(the|a|an|my|our|your)\\s+"), "")
            .replace(Regex("[^A-Za-z0-9 ]"), " ")
            .trim()
        return Correction(
            topic = MemoryExtractor.topicFrom(sentence),
            content = sentence,
            targetQuery = target.ifBlank { subject },
            oldValue = old,
        )
    }
}
