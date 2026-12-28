package host.vorv.data.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import host.vorv.data.entity.FlatMemoryImportEntity
import host.vorv.data.entity.KnowledgeEntry

/**
 * The flat-memory import queue: the ledger that makes the truth layer's
 * coverage durable.
 *
 * Every stored flat row has one row here. The bridge reads the queue instead
 * of reading the newest N rows of `knowledge`, so a row that is older than
 * any window still reaches the truth layer — the backlog drains in bounded
 * batches, and it keeps draining across restarts because the queue lives in
 * the database.
 *
 * The states are the same numbers the entity documents: 0 pending,
 * 1 imported, 2 retired, 3 handled.
 */
@Dao
interface FlatMemoryImportDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: FlatMemoryImportEntity)

    /** Does this trigger exist yet? The queue's own writer is a trigger. */
    @Query("SELECT EXISTS(SELECT 1 FROM sqlite_master WHERE type = 'trigger' AND name = :name)")
    suspend fun triggerExists(name: String): Int

    /** Is the queue empty? Then the rows written before it existed need queueing. */
    @Query("SELECT EXISTS(SELECT 1 FROM flat_memory_imports LIMIT 1)")
    suspend fun hasRows(): Int

    /** The newest row the truth layer already holds, so newer work is "fresh". */
    @Query("SELECT MAX(ts) FROM flat_memory_imports WHERE state = 1")
    suspend fun newestImportedTs(): Long?

    /**
     * Pending rows, newest first.
     *
     * A fact the user just stored must not wait behind a backlog of old
     * rows, so the fresh work goes first.
     */
    @Query("""
        SELECT k.* FROM knowledge k
        JOIN flat_memory_imports f ON f.rowId = k.id
        WHERE f.state = 0 AND f.ts > :newerThan
        ORDER BY f.ts DESC
        LIMIT :limit
    """)
    suspend fun pendingFresh(limit: Int, newerThan: Long): List<KnowledgeEntry>

    /**
     * Pending rows, oldest first.
     *
     * The backlog drains from the oldest end, so an old fact is never starved
     * by the rows above it.
     */
    @Query("""
        SELECT k.* FROM knowledge k
        JOIN flat_memory_imports f ON f.rowId = k.id
        WHERE f.state = 0
        ORDER BY f.ts ASC
        LIMIT :limit
    """)
    suspend fun pendingBacklog(limit: Int): List<KnowledgeEntry>

    /** Imported rows that are no longer active and still owe a retraction. */
    @Query("SELECT rowId FROM flat_memory_imports WHERE state = 2 ORDER BY ts ASC LIMIT :limit")
    suspend fun retired(limit: Int): List<String>

    @Query("UPDATE flat_memory_imports SET state = :state, updatedAt = :at WHERE rowId = :rowId")
    suspend fun setState(rowId: String, state: Int, at: Long)

    /**
     * Queue every row that was written before the queue existed.
     *
     * `INSERT OR IGNORE` keeps the state of a row that is already queued, so
     * this can run again without undoing any import.
     */
    @Query(
        "INSERT OR IGNORE INTO flat_memory_imports (rowId, ts, state, updatedAt) " +
            "SELECT id, ts, 0, :at FROM knowledge",
    )
    suspend fun backfill(at: Long)
}
