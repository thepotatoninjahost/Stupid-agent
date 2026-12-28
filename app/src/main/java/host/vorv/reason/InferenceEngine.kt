package host.vorv.reason

import kotlin.math.abs

/** Proof objects returned by the inference engine. */
sealed class Derivation {
    abstract val confidence: Double
    abstract val evidenceIds: List<String>

    data class Fact(
        val term: Term,
        override val confidence: Double,
        override val evidenceIds: List<String>,
        val negated: Boolean = false,
    ) : Derivation()

    data class Rule(
        val ruleId: String,
        val conclusion: Term,
        val premises: List<Derivation>,
        override val confidence: Double,
        override val evidenceIds: List<String>,
    ) : Derivation()

    data class Unknown(val reason: String) : Derivation() {
        override val confidence: Double get() = 0.0
        override val evidenceIds: List<String> get() = emptyList()
    }
}

sealed class InferenceResult {
    data class Proven(
        val term: Term,
        val confidence: Double,
        val derivation: Derivation,
    ) : InferenceResult()

    data class Negated(
        val term: Term,
        val confidence: Double,
        val derivation: Derivation,
    ) : InferenceResult()

    data class Unknown(val reason: String) : InferenceResult()
}

/**
 * Bounded backward-chaining engine (docs/PLAN-REASONING-CORE.md §5).
 *
 * - maxDepth = 12 rule applications
 * - maxBranching = 32 matches per goal
 * - budgetMs = 100 ms per query
 * A query that exceeds a bound returns Unknown naming that bound; it never loops.
 */
class InferenceEngine(
    private val store: BeliefStore,
    private val rules: List<Rule> = Rules.builtIn(),
    val maxDepth: Int = 12,
    val maxBranching: Int = 32,
    val budgetMs: Long = 100,
) {
    private data class Match(
        val bindings: Map<String, String>,
        val term: Term,
        val confidence: Double,
        val proof: Derivation,
        val negated: Boolean,
        val contradictory: Boolean = false,
    )

    private data class EdgeStep(
        val from: String,
        val to: String,
        val term: Term,
        val confidence: Double,
        val evidenceIds: List<String>,
    )

    private val transitiveRelations = setOf(
        "located-in", "part-of", "is-a", "contains", "needs", "links-to",
    )

    fun solve(query: Atom, now: Long = System.currentTimeMillis()): InferenceResult {
        val search = Search(store, now)
        val solutions = search.prove(query)
        return search.finish(query, solutions)
    }

    /**
     * One query's working set.
     *
     * A question needs the beliefs of the relations its own rules can use: the
     * question's relation, plus the two relations of the built-in rule that
     * derives it. The store is asked for those relations one at a time, so a
     * question does not read every belief and every evidence row in the truth
     * layer to answer itself.
     */
    private inner class Search(
        private val store: BeliefStore,
        @Suppress("unused") private val now: Long,
    ) {
        private val byRelation = HashMap<String, List<Belief>>()
        private val maxEdgesAtRoot = maxDepth + 1
        private var budgetHit = false
        private var depthHit = false
        private var branchHit = false
        private var sawContradiction = false
        private var contradictionKey: String? = null

        /** The beliefs of one relation, read once and kept for this query. */
        private fun beliefsFor(relation: String): List<Belief> =
            byRelation.getOrPut(relation) { store.beliefsWithRelation(relation) }

        /**
         * A query with a variable relation can be answered by any relation, so
         * it has to see them all. That is the one case that still reads the
         * whole store, and it is asked for explicitly.
         */
        private fun allBeliefs(): List<Belief> = store.all()

        fun prove(goal: Atom): List<Match> {
            val startedNs = System.nanoTime()
            val out = mutableListOf<Match>()
            val candidates = if (Atom.isVariable(goal.relation)) {
                allBeliefs()
            } else {
                beliefsFor(goal.relation)
            }

            // 1. Direct beliefs.
            var directMatches = 0
            val openQuery = Atom.isVariable(goal.subject) || Atom.isVariable(goal.objectValue)
            for (belief in candidates) {
                if (overBudget(startedNs)) {
                    budgetHit = true
                    break
                }
                val env = Rules.unify(goal, Atom.of(belief.term), emptyMap()) ?: continue
                directMatches += 1
                if (directMatches > maxBranching) {
                    branchHit = true
                    break
                }
                val truth = belief.truth
                if (truth.total <= 0.0) continue
                if (truth.isContradictory && abs(truth.frequency - 0.5) < EPS) {
                    sawContradiction = true
                    contradictionKey = belief.key
                    continue
                }
                if (truth.confidence < Truth.ANSWER_THRESHOLD) continue
                val grounded = Rules.apply(goal, env)
                if (!grounded.isGround()) continue
                val term = Term.of(grounded.subject, grounded.relation, grounded.objectValue)
                val negated = truth.frequency < 0.5
                val proof = Derivation.Fact(term, truth.confidence, belief.evidenceIds(), negated)
                // Mark contradicted values so an open question can prefer a
                // clean revised value; old evidence stays visible in the store.
                out += Match(env, term, truth.confidence, proof, negated, contradictory = truth.isContradictory && openQuery)
            }

            // 2. Transitive closure for the built-in transitive relations.
            if (!Atom.isVariable(goal.relation) && goal.relation in transitiveRelations) {
                out += transitiveMatches(goal, startedNs)
            }

            // 3. owns-through-contains: owns(?x, ?y) and contains(?y, ?z) -> owns(?x, ?z).
            if (goal.relation == "owns") {
                out += ownsThroughContains(goal, startedNs)
            }

            return out
        }

        private fun transitiveMatches(goal: Atom, startedNs: Long): List<Match> {
            val relation = goal.relation
            val rule = rules.firstOrNull { it.id == "$relation-transitive" } ?: return emptyList()
            if (Atom.isVariable(goal.subject)) return emptyList()
            val start = goal.subject
            val edges = mutableMapOf<String, MutableList<EdgeStep>>()
            for (belief in beliefsFor(relation)) {
                val truth = belief.truth
                if (truth.isContradictory && abs(truth.frequency - 0.5) < EPS) continue
                if (truth.frequency <= 0.5 || truth.confidence < Truth.ANSWER_THRESHOLD) continue
                edges.getOrPut(belief.term.subject) { mutableListOf() } += EdgeStep(
                    from = belief.term.subject,
                    to = belief.term.objectValue,
                    term = belief.term,
                    confidence = truth.confidence,
                    evidenceIds = belief.evidenceIds(),
                )
            }
            if (edges[start].isNullOrEmpty()) return emptyList()

            val out = mutableListOf<Match>()
            val visited = hashSetOf(start)
            val queue = ArrayDeque<List<EdgeStep>>()
            queue.add(emptyList())
            val maxEdges = (maxDepth - 0 + 1).coerceAtMost(maxEdgesAtRoot)

            while (queue.isNotEmpty()) {
                if (overBudget(startedNs)) {
                    budgetHit = true
                    break
                }
                val path = queue.removeFirst()
                val current = if (path.isEmpty()) start else path.last().to
                val nextEdges = edges[current].orEmpty()
                if (nextEdges.isEmpty()) continue
                if (path.size >= maxEdges) {
                    if (nextEdges.any { it.to !in visited }) depthHit = true
                    continue
                }
                for (edge in nextEdges) {
                    if (edge.to in visited) continue
                    val newPath = path + edge
                    val end = edge.to
                    if (newPath.size >= 2) {
                        val term = Term.of(start, relation, end)
                        val env = Rules.unify(goal, Atom.of(term), emptyMap())
                        if (env != null) {
                            val proof = buildTransitiveProof(rule, relation, newPath)
                            out += Match(env, term, proof.confidence, proof, false)
                            if (out.size > maxBranching) {
                                branchHit = true
                                return out
                            }
                        }
                    }
                    visited.add(end)
                    queue.add(newPath)
                }
            }
            return out
        }

        private fun ownsThroughContains(goal: Atom, startedNs: Long): List<Match> {
            val rule = rules.firstOrNull { it.id == "owns-through-contains" } ?: return emptyList()
            val containsRule = rules.firstOrNull { it.id == "contains-transitive" }
            val containsEdges = mutableMapOf<String, MutableList<EdgeStep>>()
            for (belief in beliefsFor("contains")) {
                val truth = belief.truth
                if (truth.isContradictory && abs(truth.frequency - 0.5) < EPS) continue
                if (truth.frequency <= 0.5 || truth.confidence < Truth.ANSWER_THRESHOLD) continue
                containsEdges.getOrPut(belief.term.subject) { mutableListOf() } += EdgeStep(
                    from = belief.term.subject,
                    to = belief.term.objectValue,
                    term = belief.term,
                    confidence = truth.confidence,
                    evidenceIds = belief.evidenceIds(),
                )
            }
            if (containsEdges.isEmpty()) return emptyList()

            val out = mutableListOf<Match>()
            var ownsCount = 0
            for (belief in beliefsFor("owns")) {
                if (overBudget(startedNs)) {
                    budgetHit = true
                    break
                }
                val truth = belief.truth
                if (truth.isContradictory && abs(truth.frequency - 0.5) < EPS) continue
                if (truth.frequency <= 0.5 || truth.confidence < Truth.ANSWER_THRESHOLD) continue
                // Only the owner must match the query subject; the stored object is the container.
                val envBase = Rules.unify(
                    Atom(goal.subject, "_match", "_match"),
                    Atom(belief.term.subject, "_match", "_match"),
                    emptyMap(),
                ) ?: continue
                ownsCount += 1
                if (ownsCount > maxBranching) {
                    branchHit = true
                    break
                }
                val owner = belief.term.subject
                val containedRoot = belief.term.objectValue
                if (containsEdges[containedRoot].isNullOrEmpty()) continue
                val ownsFact = Derivation.Fact(
                    belief.term,
                    truth.confidence,
                    belief.evidenceIds(),
                    false,
                )
                val maxContainsEdges = (maxDepth).coerceAtLeast(1)
                val visited = hashSetOf(containedRoot)
                val queue = ArrayDeque<List<EdgeStep>>()
                queue.add(emptyList())
                while (queue.isNotEmpty()) {
                    if (overBudget(startedNs)) {
                        budgetHit = true
                        break
                    }
                    val path = queue.removeFirst()
                    val current = if (path.isEmpty()) containedRoot else path.last().to
                    val nextEdges = containsEdges[current].orEmpty()
                    if (nextEdges.isEmpty()) continue
                    if (path.size >= maxContainsEdges) {
                        if (nextEdges.any { it.to !in visited }) depthHit = true
                        continue
                    }
                    for (edge in nextEdges) {
                        if (edge.to in visited) continue
                        val newPath = path + edge
                        val finalTerm = Term.of(owner, "owns", edge.to)
                        val containsProof = if (newPath.size == 1) {
                            Derivation.Fact(edge.term, edge.confidence, edge.evidenceIds, false)
                        } else if (containsRule != null) {
                            buildTransitiveProof(containsRule, "contains", newPath)
                        } else {
                            null
                        }
                        if (containsProof != null) {
                            val conclusionEnv = Rules.unify(goal, Atom.of(finalTerm), envBase)
                            if (conclusionEnv != null) {
                                val conf = minOf(leafMinConfidence(ownsFact), leafMinConfidence(containsProof)) * rule.confidence * 0.9
                                val ids = (ownsFact.evidenceIds + containsProof.evidenceIds).distinct()
                                val proof = Derivation.Rule(
                                    ruleId = rule.id,
                                    conclusion = finalTerm,
                                    premises = listOf(ownsFact, containsProof),
                                    confidence = conf,
                                    evidenceIds = ids,
                                )
                                out += Match(conclusionEnv, finalTerm, conf, proof, false)
                                if (out.size > maxBranching) {
                                    branchHit = true
                                    return out
                                }
                            }
                        }
                        visited.add(edge.to)
                        queue.add(newPath)
                    }
                }
            }
            return out
        }

        private fun leafMinConfidence(derivation: Derivation): Double = when (derivation) {
            is Derivation.Fact -> derivation.confidence
            is Derivation.Rule -> derivation.premises.minOfOrNull { leafMinConfidence(it) } ?: derivation.confidence
            is Derivation.Unknown -> 0.0
        }

        private fun buildTransitiveProof(rule: Rule, relation: String, path: List<EdgeStep>): Derivation {
            // The proof's confidence is its weakest premise × the rule's
            // confidence × 0.9, applied once to the derivation — not decayed
            // again at each hop (the plan requires 3–12 hop answers).
            fun step(index: Int): Derivation {
                val edge = path[index]
                val fact = Derivation.Fact(
                    edge.term,
                    edge.confidence,
                    edge.evidenceIds,
                    false,
                )
                if (index == path.lastIndex) return fact
                val rest = step(index + 1)
                val conclusion = Term.of(path[index].from, relation, path.last().to)
                val confidence = minOf(leafMinConfidence(fact), leafMinConfidence(rest)) *
                    rule.confidence * 0.9
                val ids = (fact.evidenceIds + rest.evidenceIds).distinct()
                return Derivation.Rule(
                    ruleId = rule.id,
                    conclusion = conclusion,
                    premises = listOf(fact, rest),
                    confidence = confidence,
                    evidenceIds = ids,
                )
            }
            return step(0)
        }

        private fun proofDepth(derivation: Derivation): Int = when (derivation) {
            is Derivation.Fact -> 0
            is Derivation.Unknown -> 0
            is Derivation.Rule -> 1 + (derivation.premises.maxOfOrNull { proofDepth(it) } ?: 0)
        }

        fun finish(query: Atom, rawSolutions: List<Match>): InferenceResult {
            val solutions = rawSolutions.filter {
                it.term.subject.isNotEmpty() && it.term.objectValue.isNotEmpty() &&
                    !it.term.subject.startsWith("?") && !it.term.objectValue.startsWith("?") &&
                    !it.term.subject.startsWith("?")
            }
            if (budgetHit) return InferenceResult.Unknown("time budget ${budgetMs} ms exceeded; query stopped")
            if (depthHit) return InferenceResult.Unknown("depth limit $maxDepth reached; query stopped")
            if (branchHit) return InferenceResult.Unknown("branching limit $maxBranching reached; query stopped")

            val groundQuery = !Atom.isVariable(query.subject) && !Atom.isVariable(query.objectValue)
            if (groundQuery) {
                val positive = solutions.filter { !it.negated }
                val negative = solutions.filter { it.negated }
                if (positive.isNotEmpty() && negative.isNotEmpty()) {
                    return InferenceResult.Unknown("contradictory evidence: both positive and negative proof")
                }
                if (positive.isNotEmpty()) {
                    val best = positive.maxByOrNull { it.confidence }!!
                    return InferenceResult.Proven(best.term, best.confidence, best.proof)
                }
                if (negative.isNotEmpty()) {
                    val best = negative.maxByOrNull { it.confidence }!!
                    return InferenceResult.Negated(best.term, best.confidence, best.proof)
                }
                if (sawContradiction) {
                    return InferenceResult.Unknown(
                        "contradictory evidence: ${contradictionKey ?: query} has positive and negative support",
                    )
                }
                return InferenceResult.Unknown("no proof: no stored belief or rule derives $query")
            }

            if (solutions.isEmpty()) {
                if (sawContradiction) {
                    return InferenceResult.Unknown(
                        "contradictory evidence: ${contradictionKey ?: query} has positive and negative support",
                    )
                }
                return InferenceResult.Unknown("no proof: no stored belief or rule derives $query")
            }

            // Deduplicate equal terms, keep strongest proof.
            val bestByTerm = LinkedHashMap<String, Match>()
            for (solution in solutions) {
                val key = "${solution.term.key}|${solution.negated}"
                val previous = bestByTerm[key]
                if (previous == null || solution.confidence > previous.confidence) {
                    bestByTerm[key] = solution
                }
            }
            val ranked = bestByTerm.values.sortedWith(
                compareBy<Match> { it.contradictory }
                    .thenByDescending { proofDepth(it.proof) }
                    .thenByDescending { it.confidence }
                    .thenBy { it.term.key },
            )
            val top = ranked.first()
            val topDepth = proofDepth(top.proof)
            val tied = ranked.filter {
                proofDepth(it.proof) == topDepth &&
                    abs(it.confidence - top.confidence) < 1e-6 &&
                    it.term.key != top.term.key
            }
            if (tied.any { !it.negated == !top.negated || it.negated != top.negated }) {
                val names = (listOf(top) + tied).map { "${it.term.key} (${"%.3f".format(java.util.Locale.US, it.confidence)})" }
                return InferenceResult.Unknown("contradictory evidence: multiple answers ${names.joinToString(", ")}")
            }
            if (top.negated) {
                return InferenceResult.Negated(top.term, top.confidence, top.proof)
            }
            return InferenceResult.Proven(top.term, top.confidence, top.proof)
        }

        private fun overBudget(startedNs: Long): Boolean =
            (System.nanoTime() - startedNs) / 1_000_000L > budgetMs
    }

    private companion object {
        const val EPS = 1e-9
    }
}
