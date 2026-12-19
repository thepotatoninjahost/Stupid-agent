package host.vorv.reason

/**
 * Recomputes truth from append-only evidence. Retraction only stamps a row;
 * the belief and its other evidence stay in place.
 */
class TruthMaintenance(private val store: BeliefStore) {

    fun truthOf(evidence: List<Evidence>): Truth {
        val active = evidence.filter { it.retractedAt == null }
        // A model-only sentence is quarantined: it never moves truth until a
        // non-model source corroborates the belief (docs/PLAN-REASONING-CORE.md §4.2).
        val corroborated = active.any { it.source != EvidenceSource.MODEL && !it.negated }
        var truth = Truth()
        for (row in active) {
            if (row.source == EvidenceSource.MODEL && !corroborated) continue
            truth = truth.revise(row.weight, row.negated)
        }
        return truth
    }

    fun recompute(belief: Belief): Belief =
        belief.copy(
            truth = truthOf(belief.evidence),
            updatedAt = belief.evidence.maxOfOrNull { it.at } ?: belief.updatedAt,
        )

    /** Add one evidence row and recompute the belief; appends, never overwrites. */
    fun append(
        term: Term,
        source: EvidenceSource,
        negated: Boolean = false,
        weight: Double = source.weight,
        taskId: String? = null,
        citationType: String = "memory",
        citationRef: String? = null,
        at: Long = System.currentTimeMillis(),
        id: String? = null,
    ): Belief {
        val existing = store.get(term.key) ?: Belief(term = term, updatedAt = at)
        val row = Evidence(
            id = id ?: java.util.UUID.randomUUID().toString(),
            beliefKey = term.key,
            source = source,
            weight = weight.coerceIn(0.0, 1.0),
            negated = negated,
            taskId = taskId,
            citationType = citationType,
            citationRef = citationRef,
            at = at,
        )
        val updated = recompute(existing.withEvidence(row)).copy(
            salience = salienceFor(existing.evidence.size + 1),
            lastAccessedAt = at,
            accessCount = existing.accessCount + 1,
        )
        store.put(updated)
        return updated
    }

    fun retract(beliefKey: String, evidenceId: String, now: Long = System.currentTimeMillis()): Belief? {
        val existing = store.get(beliefKey) ?: return null
        var changed = false
        val updatedEvidence = existing.evidence.map { row ->
            if (row.id == evidenceId && row.retractedAt == null) {
                changed = true
                row.copy(retractedAt = now)
            } else {
                row
            }
        }
        if (!changed) return existing
        val updated = recompute(existing.copy(evidence = updatedEvidence, updatedAt = now))
        store.put(updated)
        return updated
    }

    fun retractAll(beliefKey: String, now: Long = System.currentTimeMillis()): Belief? {
        val existing = store.get(beliefKey) ?: return null
        val updatedEvidence = existing.evidence.map { row ->
            if (row.retractedAt == null) row.copy(retractedAt = now) else row
        }
        val updated = recompute(existing.copy(evidence = updatedEvidence, updatedAt = now))
        store.put(updated)
        return updated
    }

    private fun salienceFor(evidenceCount: Int): Float =
        (0.55f + 0.05f * evidenceCount).coerceAtMost(1.0f)
}
