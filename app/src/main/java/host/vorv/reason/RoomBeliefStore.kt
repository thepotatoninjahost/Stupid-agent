package host.vorv.reason

import host.vorv.data.VorvDatabase
import host.vorv.data.entity.BeliefEntity
import host.vorv.data.entity.EvidenceEntity

/** Room-backed long-term belief store. Facts survive a process restart. */
class RoomBeliefStore(private val db: VorvDatabase) : BeliefStore {
    private val dao get() = db.reasonDao()

    override fun get(key: String): Belief? {
        val row = dao.belief(key) ?: return null
        return row.toBelief(dao.evidenceFor(key).map { it.toEvidence() })
    }

    override fun put(belief: Belief) {
        db.runInTransaction {
            dao.upsertBelief(belief.toEntity())
            if (belief.evidence.isNotEmpty()) {
                dao.upsertEvidence(belief.evidence.map { it.toEntity(belief.key) })
            }
        }
    }

    override fun all(): List<Belief> {
        val evidenceByKey = dao.allEvidence().map { it.toEvidence() }.groupBy { it.beliefKey }
        return dao.allBeliefs().map { row ->
            row.toBelief(evidenceByKey[row.termKey].orEmpty())
        }
    }

    override fun remove(key: String) {
        db.runInTransaction {
            dao.deleteEvidence(key)
            dao.deleteBelief(key)
        }
    }

    private fun Belief.toEntity() = BeliefEntity(
        termKey = term.key,
        subject = term.subject,
        relation = term.relation,
        objectValue = term.objectValue,
        positive = truth.positive,
        negative = truth.negative,
        updatedAt = updatedAt,
        salience = salience,
        accessCount = accessCount,
        lastAccessedAt = lastAccessedAt,
    )

    private fun BeliefEntity.toBelief(rows: List<Evidence>): Belief = Belief(
        term = Term(subject, relation, objectValue),
        truth = Truth(positive, negative),
        evidence = rows,
        updatedAt = updatedAt,
        salience = salience,
        accessCount = accessCount,
        lastAccessedAt = lastAccessedAt,
    )

    private fun Evidence.toEntity(key: String) = EvidenceEntity(
        id = id,
        beliefKey = key,
        source = source.id,
        weight = weight,
        negated = negated,
        taskId = taskId,
        citationType = citationType,
        citationRef = citationRef,
        at = at,
        retractedAt = retractedAt,
    )

    private fun EvidenceEntity.toEvidence() = Evidence(
        id = id,
        beliefKey = beliefKey,
        source = EvidenceSource.parse(source),
        weight = weight,
        negated = negated,
        taskId = taskId,
        citationType = citationType,
        citationRef = citationRef,
        at = at,
        retractedAt = retractedAt,
    )
}
