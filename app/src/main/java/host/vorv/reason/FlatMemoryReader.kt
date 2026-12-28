package host.vorv.reason

import host.vorv.data.dao.KnowledgeDao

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

/** Where active flat facts come from. */
interface FlatMemoryReader {
    /**
     * The newest active rows, newest first, at most [limit].
     *
     * The bridge runs on the turn path, so the read is bounded: a device with
     * tens of thousands of stored rows must not pay for all of them on every
     * message.
     */
    suspend fun activeFacts(limit: Int): List<FlatFact>

    /**
     * Is this row still active — not forgotten, not replaced by a correction?
     *
     * Asked only about the rows the bridge has actually imported, so it costs
     * one indexed lookup each and not a scan of the whole table. The answer
     * does not depend on the read window: a row that fell out of the newest-N
     * window is still retired when it is forgotten or superseded.
     */
    suspend fun isActive(id: String): Boolean
}

/** The production reader: the active rows of the associative `knowledge` table. */
class KnowledgeFlatMemoryReader(private val dao: KnowledgeDao) : FlatMemoryReader {
    override suspend fun activeFacts(limit: Int): List<FlatFact> = dao.activeAll(limit).map { row ->
        FlatFact(
            id = row.id,
            content = row.content,
            source = row.source,
            citationType = row.citationType,
            confidence = row.confidence,
            ts = row.ts,
        )
    }

    override suspend fun isActive(id: String): Boolean = dao.getActive(id) != null
}
