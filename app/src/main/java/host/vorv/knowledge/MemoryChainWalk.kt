package host.vorv.knowledge

import host.vorv.data.entity.KnowledgeEntry

/**
 * A bounded walk over relations that stored sentences state explicitly.
 *
 * `memory_recall` answers with rows whose words match the question. That is
 * the right unit for "what do you know about X", and the wrong unit for
 * "where is the key" when the store holds "The key is in the bag." and "The
 * bag is in the car." Neither row mentions the question's words together, and
 * no single row says where the key is: the answer is the chain.
 *
 * This walk reads a deliberately small, closed set of sentence shapes:
 *
 *  - `<a> is in|inside <b>` (and the inverse of `<a> contains <b>`);
 *  - `<a> implies <b>`;
 *  - `<a> is true|false`.
 *
 * Only those relations are read because only those are followed. A verb the
 * walk cannot traverse would be an edge that promises a step it never takes,
 * so `needs`, `owns`, `links to` and `depends on` are not parsed at all.
 *
 * It is not a parser and not a theorem prover. A sentence it cannot read
 * exactly yields no relation, a multi-clause sentence is not split, and an
 * ambiguous step (two different objects for the same subject and relation)
 * stops the walk rather than guessing. A cycle stops it too.
 *
 * [walk] does not read a snapshot of the store. Each hop asks
 * [rowsMentioning] for the active rows that mention the entity it just
 * reached, and it asks only for the entities it reaches. A recency window
 * would be the wrong bound here: a premise older than the window would
 * silently vanish from a chain whose terminal row is new. The caller answers
 * the query from the index, so every active row is eligible regardless of age.
 *
 * Truth questions follow `implies` from the asked entity to a terminal
 * `is true` / `is false`. Because an implication is truth-preserving, a
 * terminal value reached through those links is the value of the asked
 * entity: `true` by modus ponens, `false` by modus tollens. The conclusion is
 * emitted only when the walk actually reached one terminal row; otherwise the
 * chain is shown without a truth value.
 */
object MemoryChainWalk {

    /** What the question asks. Internal to the walk; no caller reads it back. */
    private sealed interface Goal {
        /** "where is X" — follow containment/location. */
        data class Locate(val entity: String) : Goal

        /** "is X true" — follow implication to a verdict. */
        data class Truth(val entity: String, val asked: Boolean, val label: String) : Goal
    }

    /** One stored sentence read as a directed edge. */
    data class Step(
        val entry: KnowledgeEntry,
        val from: String,
        val relation: String,
        val to: String,
    )

    data class Chain(
        /** Followed from the question's entity outwards; the last step is the terminal row. */
        val steps: List<Step>,
        /** A truth value the chain establishes, or null when it establishes none. */
        val conclusion: String?,
    )

    private const val IN = "in"
    private const val IS = "is"
    private const val IMPLIES = "implies"

    /** The walk stops after this many followed steps. */
    private const val MAX_HOPS = 8

    // One clause only: a question mark or a period is allowed, a second clause
    // is not. `.+?` keeps a multi-word entity ("porch light") intact.
    private val LOCATE_QUESTION = Regex(
        """^\s*where\s+(?:is|are)\s+(?:the\s+|a\s+|an\s+)?(.+?)\s*[?!.;,]*$""",
        RegexOption.IGNORE_CASE,
    )
    private val TRUTH_QUESTION = Regex(
        """^\s*(?:is|are)\s+(?:the\s+|a\s+|an\s+)?(.+?)\s+(true|false)\s*[?!.;,]*$""",
        RegexOption.IGNORE_CASE,
    )

    private val LOCATIVE = Regex(
        """^(?:(?:the|a|an)\s+)?([\p{L}\p{N}][\p{L}\p{N}'._@/:-]*)\s+(?:is|are)\s+(?:in|inside)\s+(?:(?:the|a|an)\s+)?([\p{L}\p{N}][\p{L}\p{N}'._@/:-]*)$""",
        RegexOption.IGNORE_CASE,
    )
    private val COPULA_TRUTH = Regex(
        """^(?:(?:the|a|an)\s+)?([\p{L}\p{N}][\p{L}\p{N}'._@/:-]*)\s+is\s+(true|false)$""",
        RegexOption.IGNORE_CASE,
    )
    private val BINARY = Regex(
        """^(?:(?:the|a|an)\s+)?([\p{L}\p{N}][\p{L}\p{N}'._@/:-]*)\s+(implies|contains)\s+(?:(?:the|a|an)\s+)?([\p{L}\p{N}][\p{L}\p{N}'._@/:-]*)$""",
        RegexOption.IGNORE_CASE,
    )

    /** The question's subject, or null when the question is not one this walk reads. */
    private fun parseGoal(query: String): Goal? {
        TRUTH_QUESTION.find(query)?.let { m ->
            val label = clean(m.groupValues[1])
            if (label.isNotEmpty()) {
                return Goal.Truth(
                    entity = label.lowercase(),
                    asked = m.groupValues[2].equals("true", ignoreCase = true),
                    label = label,
                )
            }
        }
        LOCATE_QUESTION.find(query)?.let { m ->
            val label = clean(m.groupValues[1])
            if (label.isNotEmpty()) return Goal.Locate(label.lowercase())
        }
        return null
    }

    /**
     * Reads [query]'s subject and walks the relations the store states from
     * it, asking [rowsMentioning] only for the active rows that mention the
     * entity the walk has just reached. Returns null when the question is not
     * a shape this reads or when no relation starts at its subject; a chain of
     * one row is a chain.
     *
     * [rowsMentioning] must return every active row whose text mentions the
     * entity — a row that states an edge out of the entity always mentions it,
     * so the caller's query provides the completeness. It is asked once per
     * hop, and never for an entity the walk does not reach.
     */
    suspend fun walk(
        query: String,
        rowsMentioning: suspend (String) -> List<KnowledgeEntry>,
    ): Chain? {
        val goal = parseGoal(query) ?: return null
        val edgesFrom: suspend (String) -> List<Step> = { entity ->
            rowsMentioning(entity).distinctBy { it.id }.flatMap { stepsOf(it) }
        }
        return when (goal) {
            is Goal.Locate -> locate(goal.entity, edgesFrom)
            is Goal.Truth -> truth(goal, edgesFrom)
        }
    }

    /** The edges one stored sentence states; empty when it is not a known shape. */
    fun stepsOf(entry: KnowledgeEntry): List<Step> {
        val text = entry.content.trim().trimEnd('.', '!', ';', ',').replace(Regex("\\s+"), " ")
        LOCATIVE.find(text)?.let { m ->
            return listOf(Step(entry, entity(m.groupValues[1]), IN, entity(m.groupValues[2])))
        }
        COPULA_TRUTH.find(text)?.let { m ->
            return listOf(Step(entry, entity(m.groupValues[1]), IS, m.groupValues[2].lowercase()))
        }
        BINARY.find(text)?.let { m ->
            val subject = entity(m.groupValues[1])
            val relation = m.groupValues[2].lowercase()
            val obj = entity(m.groupValues[3])
            return if (relation == "contains") {
                // "The bag contains the key." states that the key is in the
                // bag. Only that inverse edge is emitted: a location question
                // follows `in`, and the forward `contains` direction is one
                // the walk never traverses.
                listOf(Step(entry, obj, IN, subject))
            } else {
                listOf(Step(entry, subject, relation, obj))
            }
        }
        return emptyList()
    }

    private suspend fun locate(
        entity: String,
        edgesFrom: suspend (String) -> List<Step>,
    ): Chain? {
        val followed = mutableListOf<Step>()
        val visited = mutableSetOf(entity)
        var current = entity
        while (followed.size < MAX_HOPS) {
            val options = edgesFrom(current)
                .filter { it.from == current && it.relation == IN }
                .distinctBy { it.to }
            // None: this is the end of the chain. Two: the store states two
            // locations, so neither is claimed.
            if (options.size != 1) break
            val next = options.single()
            if (!visited.add(next.to)) break
            followed += next
            current = next.to
        }
        return if (followed.isEmpty()) null else Chain(followed, null)
    }

    private suspend fun truth(
        goal: Goal.Truth,
        edgesFrom: suspend (String) -> List<Step>,
    ): Chain? {
        val followed = mutableListOf<Step>()
        val visited = mutableSetOf(goal.entity)
        var current = goal.entity
        var terminal: Step? = null
        while (followed.size < MAX_HOPS) {
            // One query for this hop, used for both the verdict and the
            // implication: asking twice would double the index cost of a
            // truth walk for nothing.
            val edges = edgesFrom(current)
            val verdicts = edges
                .filter { it.from == current && it.relation == IS && (it.to == "true" || it.to == "false") }
                .distinctBy { it.to }
            if (verdicts.size == 1) {
                terminal = verdicts.single()
                followed += verdicts.single()
                break
            }
            // "X is true" and "X is false" both stored: no value is claimed.
            if (verdicts.size > 1) break
            val options = edges
                .filter { it.from == current && it.relation == IMPLIES }
                .distinctBy { it.to }
            if (options.size != 1) break
            val next = options.single()
            if (!visited.add(next.to)) break
            followed += next
            current = next.to
        }
        if (terminal == null) return if (followed.isEmpty()) null else Chain(followed, null)
        val derived = terminal.to == "true"
        val conclusion = if (derived == goal.asked) {
            null
        } else {
            "${goal.label} is ${if (derived) "true" else "false"}."
        }
        return Chain(followed, conclusion)
    }

    /** Matches the entity spelling used by [stepsOf]. */
    private fun entity(raw: String): String = clean(raw).lowercase()

    private fun clean(raw: String): String =
        raw.trim().trim('.', '!', '?', ',', ';', ':').replace(Regex("\\s+"), " ").trim()
}
