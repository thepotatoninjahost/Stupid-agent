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

/**
 * Append-only evidence rows. Retraction stamps [retractedAt], never deletes history.
 *
 * The index on `citationRef` is what lets the flat-memory bridge find its own
 * evidence for one flat row: a retirement or an edit has to retract exactly
 * that row's statements, not every statement the bridge ever imported.
 */
@Entity(
    tableName = "evidence",
    indices = [Index("beliefKey"), Index("at"), Index("citationRef")],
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

/**
 * One flat-memory row's place in the truth layer's import queue (schema v11).
 *
 * The queue is what makes the bridge's coverage durable. A read window over
 * the `knowledge` table cannot: a row older than the window is never seen
 * again and its fact is unreachable from the truth layer. Here every stored
 * row has a ledger row, so the bridge can drain the backlog in bounded
 * batches, over as many turns as it takes, and still finish it — across
 * restarts, because the ledger lives in the database.
 *
 * [state]:
 * - 0 pending: the row still has to be imported;
 * - 1 imported: its statements are in the truth layer;
 * - 2 retired: the row is no longer active and its evidence must go;
 * - 3 handled: nothing is owed any more.
 */
@Entity(
    tableName = "flat_memory_imports",
    indices = [Index(value = ["state", "ts"])],
)
data class FlatMemoryImportEntity(
    @PrimaryKey val rowId: String,
    val ts: Long,
    val state: Int,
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
