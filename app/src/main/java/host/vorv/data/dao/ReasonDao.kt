package host.vorv.data.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import host.vorv.data.entity.BeliefEntity
import host.vorv.data.entity.EvidenceEntity
import host.vorv.data.entity.ProcedureEntity
import host.vorv.data.entity.ProcedureUseEntity

/** Indexed queries for the reasoning core. No destructive operations. */
@Dao
interface ReasonDao {
    @Query("SELECT * FROM beliefs WHERE termKey = :key LIMIT 1")
    fun belief(key: String): BeliefEntity?

    @Query("SELECT * FROM evidence WHERE beliefKey = :key ORDER BY at ASC, id ASC")
    fun evidenceFor(key: String): List<EvidenceEntity>

    @Query("SELECT * FROM evidence WHERE id = :id LIMIT 1")
    fun evidenceById(id: String): EvidenceEntity?

    /**
     * Evidence rows whose id starts with [prefix], found by a range read on
     * the primary key rather than a walk over the table.
     */
    @Query("SELECT * FROM evidence WHERE id >= :prefix AND id < :prefixEnd ORDER BY id ASC")
    fun evidenceWithPrefix(prefix: String, prefixEnd: String): List<EvidenceEntity>

    /**
     * The evidence rows of one citation, found by the index on
     * `citationRef` and narrowed to the owner's id prefix.
     */
    @Query(
        "SELECT * FROM evidence WHERE citationRef = :citationRef " +
            "AND id >= :prefix AND id < :prefixEnd ORDER BY id ASC",
    )
    fun evidenceWithPrefixAndCitation(
        prefix: String,
        prefixEnd: String,
        citationRef: String,
    ): List<EvidenceEntity>

    @Query("SELECT * FROM beliefs ORDER BY updatedAt ASC, termKey ASC")
    fun allBeliefs(): List<BeliefEntity>

    /**
     * The beliefs with one relation, found by the index on `relation`.
     *
     * A question needs the relations its own rules can use, not every belief
     * in the store. The evidence for those beliefs comes with them.
     */
    @Query("SELECT * FROM beliefs WHERE relation = :relation ORDER BY updatedAt ASC, termKey ASC")
    fun beliefsWithRelation(relation: String): List<BeliefEntity>

    /** The beliefs that mention one subject, found by the index on `subject`. */
    @Query("SELECT * FROM beliefs WHERE subject = :subject ORDER BY updatedAt ASC, termKey ASC")
    fun beliefsWithSubject(subject: String): List<BeliefEntity>

    /** The evidence rows of a set of beliefs, in one read. */
    @Query("SELECT * FROM evidence WHERE beliefKey IN (:keys) ORDER BY at ASC, id ASC")
    fun evidenceForKeys(keys: List<String>): List<EvidenceEntity>

    @Query("SELECT * FROM evidence ORDER BY beliefKey ASC, at ASC, id ASC")
    fun allEvidence(): List<EvidenceEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun upsertBelief(belief: BeliefEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun upsertEvidence(rows: List<EvidenceEntity>)

    @Query("DELETE FROM evidence WHERE beliefKey = :key")
    fun deleteEvidence(key: String)

    @Query("DELETE FROM beliefs WHERE termKey = :key")
    fun deleteBelief(key: String)

    @Query("SELECT * FROM procedures WHERE name = :name LIMIT 1")
    fun procedureByName(name: String): ProcedureEntity?

    @Query("SELECT * FROM procedures WHERE id = :id LIMIT 1")
    fun procedureById(id: String): ProcedureEntity?

    @Query("SELECT * FROM procedures ORDER BY updatedAt ASC, id ASC")
    fun allProcedures(): List<ProcedureEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun upsertProcedure(row: ProcedureEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertUse(row: ProcedureUseEntity)

    @Query("SELECT * FROM procedure_uses WHERE procedureId = :procedureId ORDER BY at ASC, id ASC")
    fun usesFor(procedureId: String): List<ProcedureUseEntity>

    @Query("SELECT * FROM procedure_uses ORDER BY at ASC, id ASC")
    fun allUses(): List<ProcedureUseEntity>
}
