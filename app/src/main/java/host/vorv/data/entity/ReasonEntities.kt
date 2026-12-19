package host.vorv.data.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/** Long-term belief truth, one row per canonical term (schema v10). */
@Entity(
    tableName = "beliefs",
    indices = [Index("subject"), Index("relation"), Index("updatedAt")],
)
data class BeliefEntity(
    @PrimaryKey val termKey: String,
    val subject: String,
    val relation: String,
    val objectValue: String,
    val positive: Double,
    val negative: Double,
    val updatedAt: Long,
    val salience: Float,
    val accessCount: Int,
    val lastAccessedAt: Long,
)

/** Append-only evidence rows. Retraction stamps [retractedAt], never deletes history. */
@Entity(
    tableName = "evidence",
    indices = [Index("beliefKey"), Index("at")],
)
data class EvidenceEntity(
    @PrimaryKey val id: String,
    val beliefKey: String,
    val source: String,
    val weight: Double,
    val negated: Boolean,
    val taskId: String?,
    val citationType: String,
    val citationRef: String?,
    val at: Long,
    val retractedAt: Long?,
)

/** A verified tool procedure; only promoted from a successful task with real tool results. */
@Entity(
    tableName = "procedures",
    indices = [Index(value = ["name"], unique = true), Index("updatedAt")],
)
data class ProcedureEntity(
    @PrimaryKey val id: String,
    val name: String,
    val stepsJson: String,
    val preconditionsJson: String,
    val postcondition: String,
    val toolFingerprint: String,
    val status: String,
    val verifiedTaskId: String,
    val successCount: Int,
    val failCount: Int,
    val createdAt: Long,
    val updatedAt: Long,
)

/** One reuse or demotion event for a procedure, with task provenance. */
@Entity(
    tableName = "procedure_uses",
    indices = [Index("procedureId"), Index("taskId")],
)
data class ProcedureUseEntity(
    @PrimaryKey val id: String,
    val procedureId: String,
    val taskId: String,
    val ok: Boolean,
    val reason: String,
    val at: Long,
)
