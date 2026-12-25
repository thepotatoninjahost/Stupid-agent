package host.vorv.knowledge

import host.vorv.data.VorvDatabase
import host.vorv.data.entity.KnowledgeEntry
import host.vorv.data.entity.MemoryVectorEntity
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.math.sqrt

/**
 * The meaning index: notes and questions become number lists ([Embedder]) and
 * the lists are compared by closeness (cosine) instead of by shared words.
 *
 * The lists are STORED ON THE PHONE (`memory_vectors`), so a lookup sends only
 * the question, not every note. A new or changed note is added as it is
 * written; notes written while the cloud was away are caught up, in batches,
 * on the next lookup.
 *
 * What leaves the phone: the note text, once, when it is indexed, and the
 * question, once per lookup, to the provider the owner already chose.
 */
class MemoryMeaningIndex(
    private val db: VorvDatabase,
    private val embedder: Embedder,
    /** Notes per request. 64 small notes is well under every provider's cap. */
    private val batchSize: Int = 64,
    /** Below this closeness the note is not offered. */
    private val minCloseness: Float = 0.35f,
) : MeaningRecall {

    override suspend fun index(entries: List<KnowledgeEntry>) {
        val active = entries.filter { it.forgottenAt == null }
        if (active.isEmpty()) return
        val model = embedder.model()
        active.chunked(batchSize).forEach { chunk ->
            val vectors = embedder.embed(chunk.map { textOf(it) })
            if (vectors.size != chunk.size) {
                throw MeaningUnavailable(
                    "the provider returned ${vectors.size} vectors for ${chunk.size} notes",
                )
            }
            val dim = vectors.first().size
            if (dim == 0 || vectors.any { it.size != dim }) {
                throw MeaningUnavailable("the provider returned vectors of different lengths")
            }
            chunk.forEachIndexed { i, entry ->
                db.memoryVectorDao().upsert(
                    MemoryVectorEntity(
                        memoryId = entry.id,
                        model = model,
                        contentHash = contentHash(entry),
                        dim = dim,
                        vector = encode(vectors[i]),
                    ),
                )
            }
        }
    }

    override suspend fun search(query: String, limit: Int): List<Pair<KnowledgeEntry, Float>> {
        if (limit <= 0) return emptyList()
        val model = embedder.model()
        val active = db.knowledgeDao().activeRecent(MAX_NOTES)
        if (active.isEmpty()) return emptyList()

        var stored = db.memoryVectorDao().byModel(model).associateBy { it.memoryId }
        // New, changed and un-indexed notes are added now, in batches. On a
        // fresh install this is the one-time catch-up; afterwards it is empty.
        val missing = active.filter { stored[it.id]?.contentHash != contentHash(it) }
        if (missing.isNotEmpty()) {
            index(missing)
            stored = db.memoryVectorDao().byModel(model).associateBy { it.memoryId }
        }

        val queryVector = embedder.embed(listOf(query), query = true).singleOrNull()
            ?: throw MeaningUnavailable("the provider returned no vector for the question")

        return active
            .mapNotNull { entry ->
                val row = stored[entry.id] ?: return@mapNotNull null
                val vector = decode(row)
                if (vector.size != queryVector.size) return@mapNotNull null
                entry to cosine(queryVector, vector)
            }
            .filter { it.second >= minCloseness }
            .sortedByDescending { it.second }
            .take(limit)
    }

    override suspend fun near(entry: KnowledgeEntry, limit: Int): List<Pair<KnowledgeEntry, Float>> {
        if (limit <= 0) return emptyList()
        val model = embedder.model()
        val active = db.knowledgeDao().activeRecent(MAX_NOTES)
        if (active.isEmpty()) return emptyList()
        // Nearness is a relation between vectors already stored on the phone.
        // It makes no cloud call, so it still works when the cloud is down; a
        // note without a current stored vector is skipped until a query or
        // write catches it up.
        val stored = db.memoryVectorDao().byModel(model).associateBy { it.memoryId }
        val targetRow = stored[entry.id]?.takeIf { it.contentHash == contentHash(entry) }
            ?: return emptyList()
        val target = decode(targetRow)
        if (target.isEmpty()) return emptyList()
        return active
            .filter { it.id != entry.id && !MemoryCorrections.looksLikeQuestion(it.content) }
            .mapNotNull { other ->
                val row = stored[other.id]?.takeIf { it.contentHash == contentHash(other) }
                    ?: return@mapNotNull null
                val vector = decode(row)
                if (vector.size != target.size) return@mapNotNull null
                other to cosine(target, vector)
            }
            .filter { it.second >= minCloseness }
            .sortedByDescending { it.second }
            .take(limit)
    }

    companion object {
        /**
         * The most notes one lookup reads. The whole flat memory is far smaller
         * than this; the cap only stops a runaway table from costing a second.
         */
        const val MAX_NOTES = 5_000

        internal fun textOf(entry: KnowledgeEntry): String = textOf(entry.topic, entry.content)

        /** Same note text for a web node, so flat notes and web nodes share one rule. */
        internal fun textOf(topic: String, content: String): String =
            (topic + ". " + content).trim().take(MAX_TEXT_CHARS)

        /** Enough of a note to place its meaning; bounded so one note cannot cost a huge request. */
        internal const val MAX_TEXT_CHARS = 2_000

        internal fun contentHash(entry: KnowledgeEntry): String = contentHash(entry.topic, entry.content)

        internal fun contentHash(topic: String, content: String): String {
            val md = MessageDigest.getInstance("SHA-256")
            val bytes = md.digest((topic + "\u0000" + content).toByteArray())
            return bytes.joinToString("") { "%02x".format(it) }
        }

        internal fun encode(vector: FloatArray): ByteArray {
            val buffer = ByteBuffer.allocate(vector.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            vector.forEach { buffer.putFloat(it) }
            return buffer.array()
        }

        internal fun decode(row: MemoryVectorEntity): FloatArray {
            if (row.vector.size != row.dim * 4) return FloatArray(0)
            val buffer = ByteBuffer.wrap(row.vector).order(ByteOrder.LITTLE_ENDIAN)
            return FloatArray(row.dim) { buffer.float }
        }

        internal fun cosine(a: FloatArray, b: FloatArray): Float {
            if (a.size != b.size || a.isEmpty()) return 0f
            var dot = 0.0
            var na = 0.0
            var nb = 0.0
            for (i in a.indices) {
                dot += a[i] * b[i]
                na += a[i] * a[i]
                nb += b[i] * b[i]
            }
            if (na == 0.0 || nb == 0.0) return 0f
            return (dot / (sqrt(na) * sqrt(nb))).toFloat()
        }
    }
}
