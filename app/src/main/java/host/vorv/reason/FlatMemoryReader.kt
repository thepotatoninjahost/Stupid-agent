package host.vorv.reason

import host.vorv.data.FlatImportTriggers
import host.vorv.data.VorvDatabase

/**
 * One active flat-memory row, as the truth layer sees it.
 *
 * The truth layer never touches the `knowledge` table directly: it reads
 * active rows through this seam, so the same import logic can run against Room
 * in production and against a list in a test.
 */
data class FlatFact(
    val id: String,
    val content: String,
    val source: String,
    val citationType: String,
    val confidence: Float,
    val ts: Long,
)

/**
 * Where the truth layer's flat facts come from.
 *
 * The bridge used to ask for "the newest N active rows". That window is what
 * made old facts unreachable: a row older than N was never offered again, so
 * it could never become provable, however many turns went by. This port
 * offers work instead of rows: a queue of the flat rows whose import is
 * still owed, a queue of the rows whose evidence has to be retracted, and the
 * marks that close each piece of work.
 *
 * The queue is durable — it lives in the database — so the backlog keeps
 * draining across restarts, and every batch is bounded, so a turn never pays
 * for the whole table.
 */
interface FlatMemoryReader {

    /**
     * Make sure the import queue exists and that every stored row is queued.
     *
     * Called at the start of every sync. It is cheap once the queue is
     * there: the bridge only writes the queue's triggers and backfills the
     * rows that were stored before the queue existed.
     */
    suspend fun prepareImportQueue()

    /**
     * Pending rows, newest first, at most [limit].
     *
     * A fact the user just stored must not wait behind a backlog of old
     * rows, so the fresh work goes first. [newerThan] is the newest row the
     * truth layer already holds.
     */
    suspend fun pendingFacts(limit: Int, newerThan: Long): List<FlatFact>

    /**
     * Pending rows, oldest first, at most [limit].
     *
     * The backlog drains from the oldest end, so an old fact is never
     * starved by the rows above it.
     */
    suspend fun backlogFacts(limit: Int): List<FlatFact>

    /**
     * Imported rows that are no longer active and still owe a retraction, at
     * most [limit].
     */
    suspend fun retiredRowIds(limit: Int): List<String>

    /** The newest ts of a row the truth layer already holds. */
    suspend fun newestImportedTs(): Long

    /** Mark a row as imported: its statements are in the truth layer. */
    suspend fun markImported(rowId: String)

    /** Mark a row as handled: nothing is owed for it any more. */
    suspend fun markHandled(rowId: String)

    /**
     * Is this row still active — not forgotten, not replaced by a correction?
     *
     * Asked only about the rows the bridge is actually importing, so it
     * costs one indexed lookup each and not a scan of the whole table. The
     * answer does not depend on any read window: a row that fell out of the
     * newest-N window is still retired when it is forgotten or superseded.
     */
    suspend fun isActive(id: String): Boolean
}

/** The production reader: the flat rows of the associative `knowledge` table. */
class KnowledgeFlatMemoryReader(private val db: VorvDatabase) : FlatMemoryReader {

    private val dao get() = db.knowledgeDao()
    private val imports get() = db.flatMemoryImportDao()

    override suspend fun prepareImportQueue() {
        val fresh = imports.triggerExists(FlatImportTriggers.MARKER) == 0
        if (fresh) {
            // The triggers first, the backfill second: a row written between
            // the two is caught by the trigger, a row written before them is
            // caught by the backfill.
            val handle = db.openHelper.writableDatabase
            for (trigger in FlatImportTriggers.ALL) {
                handle.execSQL(trigger)
            }
        }
        if (imports.hasRows() == 0) {
            // Every row stored before the queue existed is queued now. This
            // runs once: after it the queue is not empty.
            imports.backfill(System.currentTimeMillis())
        }
    }

    override suspend fun pendingFacts(limit: Int, newerThan: Long): List<FlatFact> =
        imports.pendingFresh(limit, newerThan).map { it.toFlatFact() }

    override suspend fun backlogFacts(limit: Int): List<FlatFact> =
        imports.pendingBacklog(limit).map { it.toFlatFact() }

    override suspend fun retiredRowIds(limit: Int): List<String> = imports.retired(limit)

    override suspend fun newestImportedTs(): Long = imports.newestImportedTs() ?: 0L

    override suspend fun markImported(rowId: String) {
        imports.setState(rowId, STATE_IMPORTED, System.currentTimeMillis())
    }

    override suspend fun markHandled(rowId: String) {
        imports.setState(rowId, STATE_HANDLED, System.currentTimeMillis())
    }

    override suspend fun isActive(id: String): Boolean = dao.getActive(id) != null

    private fun host.vorv.data.entity.KnowledgeEntry.toFlatFact() = FlatFact(
        id = id,
        content = content,
        source = source,
        citationType = citationType,
        confidence = confidence,
        ts = ts,
    )

    companion object {
        const val STATE_PENDING = 0
        const val STATE_IMPORTED = 1
        const val STATE_RETIRED = 2
        const val STATE_HANDLED = 3
    }
}
