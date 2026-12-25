package host.vorv.reason

/**
 * A small Horn-style term language (docs/PLAN-REASONING-CORE.md §5).
 * Variables begin with `?`; constants are canonical terms.
 */
data class Atom(
    val subject: String,
    val relation: String,
    val objectValue: String,
) {
    fun isGround(): Boolean = !isVariable(subject) && !isVariable(relation) && !isVariable(objectValue)

    companion object {
        fun of(term: Term): Atom = Atom(term.subject, term.relation, term.objectValue)

        fun isVariable(value: String): Boolean = value.startsWith("?")

        fun ground(subject: String, relation: String, objectValue: String): Atom =
            Atom(Term.normalizePart(subject), Term.normalizeRelation(relation), Term.normalizePart(objectValue))
    }
}

data class Rule(
    val id: String,
    val premises: List<Atom>,
    val conclusion: Atom,
    val confidence: Double = 0.9,
)

object Rules {
    val BUILT_IN: List<Rule> = listOf(
        // Built-in logical rules are deductively valid (confidence 1.0); the
        // weighted 0.9 inference factor is applied once to the derived answer.
        Rule(
            "located-in-transitive",
            listOf(Atom("?x", "located-in", "?y"), Atom("?y", "located-in", "?z")),
            Atom("?x", "located-in", "?z"),
            confidence = 1.0,
        ),
        Rule(
            "part-of-transitive",
            listOf(Atom("?x", "part-of", "?y"), Atom("?y", "part-of", "?z")),
            Atom("?x", "part-of", "?z"),
            confidence = 1.0,
        ),
        Rule(
            "is-a-transitive",
            listOf(Atom("?x", "is-a", "?y"), Atom("?y", "is-a", "?z")),
            Atom("?x", "is-a", "?z"),
            confidence = 1.0,
        ),
        Rule(
            "contains-transitive",
            listOf(Atom("?x", "contains", "?y"), Atom("?y", "contains", "?z")),
            Atom("?x", "contains", "?z"),
            confidence = 1.0,
        ),
        Rule(
            "needs-transitive",
            listOf(Atom("?x", "needs", "?y"), Atom("?y", "needs", "?z")),
            Atom("?x", "needs", "?z"),
            confidence = 1.0,
        ),
        Rule(
            "links-to-transitive",
            listOf(Atom("?x", "links-to", "?y"), Atom("?y", "links-to", "?z")),
            Atom("?x", "links-to", "?z"),
            confidence = 1.0,
        ),
        Rule(
            "owns-through-contains",
            listOf(Atom("?x", "owns", "?y"), Atom("?y", "contains", "?z")),
            Atom("?x", "owns", "?z"),
            confidence = 1.0,
        ),
    )

    fun builtIn(): List<Rule> = BUILT_IN

    /** Resolve a variable through the current bindings, following chains. */
    fun resolve(value: String, bindings: Map<String, String>): String {
        var current = value
        val seen = HashSet<String>()
        while (current.startsWith("?") && seen.add(current)) {
            val next = bindings[current] ?: break
            if (next == current) break
            current = next
        }
        return current
    }

    fun apply(atom: Atom, bindings: Map<String, String>): Atom = Atom(
        resolve(atom.subject, bindings),
        resolve(atom.relation, bindings),
        resolve(atom.objectValue, bindings),
    )

    /**
     * Unify two atoms and extend [initial]. Variables may appear in either
     * atom; a variable binds to a constant or to another variable which later
     * bindings resolve. Returns null on a constant clash.
     */
    fun unify(pattern: Atom, target: Atom, initial: Map<String, String> = emptyMap()): Map<String, String>? {
        val bindings = initial.toMutableMap()

        fun resolve(value: String): String {
            var current = value
            val seen = HashSet<String>()
            while (current.startsWith("?") && seen.add(current)) {
                val next = bindings[current] ?: break
                if (next == current) break
                current = next
            }
            return current
        }

        fun unifyValue(a: String, b: String): Boolean {
            val ra = resolve(a)
            val rb = resolve(b)
            if (ra == rb) return true
            if (ra.startsWith("?") && rb.startsWith("?")) {
                bindings[ra] = rb
                return true
            }
            if (ra.startsWith("?")) {
                bindings[ra] = rb
                return true
            }
            if (rb.startsWith("?")) {
                bindings[rb] = ra
                return true
            }
            return false
        }

        if (!unifyValue(pattern.subject, target.subject)) return null
        if (!unifyValue(pattern.relation, target.relation)) return null
        if (!unifyValue(pattern.objectValue, target.objectValue)) return null
        return bindings
    }

    /** Rename rule variables per invocation so nested calls never collide. */
    fun rename(rule: Rule, suffix: Int): Rule {
        fun bind(value: String): String = if (value.startsWith("?")) "${value}_$suffix" else value
        fun atom(a: Atom): Atom = Atom(bind(a.subject), bind(a.relation), bind(a.objectValue))

        return Rule(
            id = rule.id,
            premises = rule.premises.map { atom(it) },
            conclusion = atom(rule.conclusion),
            confidence = rule.confidence,
        )
    }
}
