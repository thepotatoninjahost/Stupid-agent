package host.vorv.knowledge

import host.vorv.data.VorvDatabase
import host.vorv.data.entity.KnowledgeEdgeEntity
import host.vorv.data.entity.KnowledgeNodeEntity
import host.vorv.data.entity.MemoryVectorEntity

/**
 * Meaning for the knowledge web: nodes get number lists (embeddings) through
 * the owner's existing cloud key, stored on the phone under `web:<node id>`.
 * The stored lists make three things work by meaning instead of shared words:
 *
 *  - seeding: a message wakes a node that means the same thing even when it
 *    shares no token with it;
 *  - relatedness: a new node connects by nearness, and `memory_web` can show
 *    near nodes that have no stored edge;
 *  - recombination: an awake note is paired with a remote note (low closeness)
 *    as a real, side-by-side prompt candidate — the web never invents text.
 *
 * When the setting is off or the cloud is unavailable every call throws
 * [MeaningUnavailable]; callers fall back to words and say so where the owner
 * sees the output. Vectors from different models are never compared.
 */
class KnowledgeWebMeaning(
    private val db: VorvDatabase,
    private val embedder: Embedder?,
    private val enabled: suspend () -> Boolean = { embedder != null },
    /** Nodes per embedding request. */
    private val batchSize: Int = 64,
    /**
     * At or above this closeness a QUESTION wakes a note. Question-to-note
     * closeness sits lower than note-to-note closeness on the shipped NVIDIA
     * embedding model (measured: a related question scored 0.34, an unrelated
     * one 0.12); this floor keeps unrelated questions empty.
     */
    private val minSeedCloseness: Float = 0.22f,
    /** At or above this closeness one NOTE is related to another note. */
    private val minCloseness: Float = 0.45f,
    /** At or below this closeness two notes are unrelated enough to recombine. */
    private val remoteCloseness: Float = 0.35f,
) {

    /** Constructor for callers with no setting switch (tests and simple use). */
    constructor(db: VorvDatabase, embedder: Embedder) : this(
        db,
        embedder,
        { true },
    )

    private suspend fun requireEmbedder(): Embedder {
        val e = embedder ?: throw MeaningUnavailable("no cloud key is saved")
        if (!enabled()) throw MeaningUnavailable("find-by-meaning setting is off")
        return e
    }

    private fun key(id: String) = "web:$id"

    private fun hashOf(node: KnowledgeNodeEntity): String =
        MemoryMeaningIndex.contentHash(node.topic, node.content)

    private fun textOf(node: KnowledgeNodeEntity): String =
        MemoryMeaningIndex.textOf(node.topic, node.content)

    private fun toGraphNode(node: KnowledgeNodeEntity) = KnowledgeGraph.Node(
        id = node.id,
        kind = node.kind,
        topic = node.topic,
        content = node.content,
        salience = node.salience,
        accessCount = node.accessCount,
    )

    /**
     * Embed every active node whose stored vector is missing, stale or from
     * another model. One batch request per [batchSize] nodes.
     */
    suspend fun indexNodes(nodes: List<KnowledgeNodeEntity>) {
        val active = nodes.filter { it.forgottenAt == null }.distinctBy { it.id }
        if (active.isEmpty()) return
        val emb = requireEmbedder()
        indexWith(emb, emb.model(), active)
    }

    private suspend fun indexWith(emb: Embedder, model: String, nodes: List<KnowledgeNodeEntity>) {
        nodes.chunked(batchSize).forEach { chunk ->
            val vectors = emb.embed(chunk.map { textOf(it) })
            if (vectors.size != chunk.size) {
                throw MeaningUnavailable(
                    "the provider returned ${vectors.size} vectors for ${chunk.size} nodes",
                )
            }
            val dim = vectors.first().size
            if (dim == 0 || vectors.any { it.size != dim }) {
                throw MeaningUnavailable("the provider returned vectors of different lengths")
            }
            chunk.forEachIndexed { i, node ->
                db.memoryVectorDao().upsert(
                    MemoryVectorEntity(
                        memoryId = key(node.id),
                        model = model,
                        contentHash = hashOf(node),
                        dim = dim,
                        vector = MemoryMeaningIndex.encode(vectors[i]),
                    ),
                )
            }
        }
    }

    /** Stored vectors for these active nodes, indexing new or changed ones first. */
    private suspend fun vectorsFor(
        nodes: List<KnowledgeNodeEntity>,
        emb: Embedder,
        model: String,
    ): Map<String, FloatArray> {
        val active = nodes.filter { it.forgottenAt == null }.distinctBy { it.id }
        if (active.isEmpty()) return emptyMap()
        var stored = db.memoryVectorDao().byModel(model).associateBy { it.memoryId }
        val missing = active.filter { stored[key(it.id)]?.contentHash != hashOf(it) }
        if (missing.isNotEmpty()) {
            indexWith(emb, model, missing)
            stored = db.memoryVectorDao().byModel(model).associateBy { it.memoryId }
        }
        return active.mapNotNull { node ->
            val row = stored[key(node.id)] ?: return@mapNotNull null
            val vector = MemoryMeaningIndex.decode(row)
            if (vector.isEmpty()) null else node.id to vector
        }.toMap()
    }

    /** Meaning closeness of each active node to [message], above the nearness threshold. */
    suspend fun seedScores(message: String, nodes: List<KnowledgeNodeEntity>): Map<String, Float> {
        if (message.isBlank() || nodes.isEmpty()) return emptyMap()
        val emb = requireEmbedder()
        val model = emb.model()
        val vectors = vectorsFor(nodes, emb, model)
        if (vectors.isEmpty()) return emptyMap()
        val queryVector = emb.embed(listOf(message), query = true).singleOrNull()
            ?: throw MeaningUnavailable("the provider returned no vector for the message")
        return nodes.mapNotNull { node ->
            val vector = vectors[node.id] ?: return@mapNotNull null
            if (vector.size != queryVector.size) return@mapNotNull null
            val closeness = MemoryMeaningIndex.cosine(queryVector, vector)
            if (closeness >= minSeedCloseness) node.id to closeness else null
        }.toMap()
    }

    /** Active nodes nearest in meaning to [query], best first. */
    suspend fun searchNodes(
        query: String,
        nodes: List<KnowledgeNodeEntity>,
        limit: Int,
    ): List<Pair<KnowledgeNodeEntity, Float>> {
        if (limit <= 0 || query.isBlank() || nodes.isEmpty()) return emptyList()
        val emb = requireEmbedder()
        val model = emb.model()
        val active = nodes.filter { it.forgottenAt == null }.distinctBy { it.id }
        if (active.isEmpty()) return emptyList()
        val vectors = vectorsFor(active, emb, model)
        if (vectors.isEmpty()) return emptyList()
        val queryVector = emb.embed(listOf(query), query = true).singleOrNull()
            ?: throw MeaningUnavailable("the provider returned no vector for the query")
        return active.mapNotNull { node ->
            val vector = vectors[node.id] ?: return@mapNotNull null
            if (vector.size != queryVector.size) return@mapNotNull null
            val closeness = MemoryMeaningIndex.cosine(queryVector, vector)
            if (closeness >= minSeedCloseness) node to closeness else null
        }.sortedWith(
            compareByDescending<Pair<KnowledgeNodeEntity, Float>> { it.second }
                .thenBy { it.first.id },
        ).take(limit)
    }

    /** Nodes near [nodeId] in meaning, even when they share no word or edge. */
    suspend fun nearNodes(
        nodeId: String,
        nodes: List<KnowledgeNodeEntity>,
        limit: Int = 3,
    ): List<Pair<KnowledgeNodeEntity, Float>> {
        if (limit <= 0 || nodes.isEmpty()) return emptyList()
        val emb = requireEmbedder()
        val model = emb.model()
        val active = nodes.filter { it.forgottenAt == null }.distinctBy { it.id }
        if (active.none { it.id == nodeId }) return emptyList()
        // Nearness between existing notes needs no cloud call: it compares the
        // vectors already stored on the phone. Unindexed or changed nodes are
        // skipped until a query or write catches them up.
        val stored = db.memoryVectorDao().byModel(model).associateBy { it.memoryId }
        fun storedVector(node: KnowledgeNodeEntity): FloatArray? {
            val row = stored[key(node.id)]?.takeIf { it.contentHash == hashOf(node) }
                ?: return null
            return MemoryMeaningIndex.decode(row).takeIf { it.isNotEmpty() }
        }
        val target = storedVector(active.first { it.id == nodeId }) ?: return emptyList()
        return active
            .filter { it.id != nodeId }
            .mapNotNull { node ->
                val vector = storedVector(node) ?: return@mapNotNull null
                if (vector.size != target.size) return@mapNotNull null
                val closeness = MemoryMeaningIndex.cosine(target, vector)
                if (closeness >= minCloseness) node to closeness else null
            }
            .sortedWith(
                compareByDescending<Pair<KnowledgeNodeEntity, Float>> { it.second }
                    .thenBy { it.first.id },
            )
            .take(limit)
    }

    /** Existing nodes related to [node] by meaning nearness, strongest first. */
    suspend fun relatedNodes(
        node: KnowledgeNodeEntity,
        pool: List<KnowledgeNodeEntity>,
        limit: Int = 3,
    ): List<Pair<KnowledgeNodeEntity, Float>> {
        if (limit <= 0) return emptyList()
        val emb = requireEmbedder()
        val model = emb.model()
        val all = (listOf(node) + pool).filter { it.forgottenAt == null }.distinctBy { it.id }
        val vectors = vectorsFor(all, emb, model)
        val target = vectors[node.id] ?: return emptyList()
        return pool.filter { it.id != node.id && it.forgottenAt == null }
            .mapNotNull { other ->
                val vector = vectors[other.id] ?: return@mapNotNull null
                if (vector.size != target.size) return@mapNotNull null
                val closeness = MemoryMeaningIndex.cosine(target, vector)
                if (closeness >= minCloseness) other to closeness else null
            }
            .sortedWith(
                compareByDescending<Pair<KnowledgeNodeEntity, Float>> { it.second }
                    .thenBy { it.first.id },
            )
            .take(limit)
    }

    /** One remote existing node for [node], or null when no node is far enough. */
    suspend fun remoteNode(
        node: KnowledgeNodeEntity,
        pool: List<KnowledgeNodeEntity>,
    ): Pair<KnowledgeNodeEntity, Float>? {
        val emb = requireEmbedder()
        val model = emb.model()
        val all = (listOf(node) + pool).filter { it.forgottenAt == null }.distinctBy { it.id }
        val vectors = vectorsFor(all, emb, model)
        val target = vectors[node.id] ?: return null
        return pool.filter { it.id != node.id && it.forgottenAt == null }
            .mapNotNull { other ->
                val vector = vectors[other.id] ?: return@mapNotNull null
                if (vector.size != target.size) return@mapNotNull null
                val closeness = MemoryMeaningIndex.cosine(target, vector)
                if (closeness <= remoteCloseness) other to closeness else null
            }
            .sortedWith(
                compareBy<Pair<KnowledgeNodeEntity, Float>> { it.second }
                    .thenByDescending { it.first.salience }
                    .thenBy { it.first.id },
            )
            .firstOrNull()
    }

    /**
     * Recombination candidates for an activation: real notes paired across
     * low meaning closeness. No new note text is created here.
     */
    suspend fun recombinations(
        activation: KnowledgeGraph.Activation,
        pool: List<KnowledgeNodeEntity>,
        maxPairs: Int = 2,
    ): List<KnowledgeGraph.Recombination> {
        if (activation.nodes.isEmpty() || pool.isEmpty() || maxPairs <= 0) return emptyList()
        val emb = requireEmbedder()
        val model = emb.model()
        val all = (pool + activation.nodes.map { n ->
            KnowledgeNodeEntity(
                id = n.id,
                kind = n.kind,
                topic = n.topic,
                content = n.content,
                source = "",
                salience = n.salience,
                accessCount = n.accessCount,
            )
        }).filter { it.forgottenAt == null }.distinctBy { it.id }
        val vectors = vectorsFor(all, emb, model)
        val poolNodes = all.map { toGraphNode(it) }
        return KnowledgeGraph.recombine(
            active = activation.nodes,
            pool = poolNodes,
            vectors = vectors,
            maxPairs = maxPairs,
            maxCloseness = remoteCloseness,
        )
    }

    /**
     * Write the two kinds of meaning links for a new node: up to three
     * `related` edges by nearness, and one `recombines` edge to a remote note.
     * The unique edge index makes a repeat a refresh, not a duplicate.
     */
    suspend fun linkNode(node: KnowledgeNodeEntity, poolOverride: List<KnowledgeNodeEntity>? = null) {
        if (node.forgottenAt != null) return
        val dao = db.knowledgeGraphDao()
        val pool = (poolOverride ?: dao.activeNodes())
            .filter { it.forgottenAt == null && it.id != node.id }
            .distinctBy { it.id }
        val emb = requireEmbedder()
        val model = emb.model()
        val all = (listOf(node) + pool).distinctBy { it.id }
        val vectors = vectorsFor(all, emb, model)
        val target = vectors[node.id] ?: throw MeaningUnavailable("the new node has no vector")
        val scored = pool.mapNotNull { other ->
            val vector = vectors[other.id] ?: return@mapNotNull null
            if (vector.size != target.size) return@mapNotNull null
            other to MemoryMeaningIndex.cosine(target, vector)
        }
        val now = System.currentTimeMillis()
        scored
            .filter { it.second >= minCloseness }
            .sortedWith(
                compareByDescending<Pair<KnowledgeNodeEntity, Float>> { it.second }
                    .thenBy { it.first.id },
            )
            .take(3)
            .forEach { (other, closeness) ->
                dao.upsertEdge(
                    KnowledgeEdgeEntity(
                        fromId = node.id,
                        toId = other.id,
                        relation = "related",
                        weight = closeness.coerceIn(0.15f, 0.9f),
                        ts = now,
                    ),
                )
            }
        scored
            .filter { it.second <= remoteCloseness }
            .sortedWith(
                compareBy<Pair<KnowledgeNodeEntity, Float>> { it.second }
                    .thenByDescending { it.first.salience }
                    .thenBy { it.first.id },
            )
            .firstOrNull()
            ?.let { (other, closeness) ->
                dao.upsertEdge(
                    KnowledgeEdgeEntity(
                        fromId = node.id,
                        toId = other.id,
                        relation = "recombines",
                        // A remote bridge is a weak association: it records the
                        // creative link without claiming the notes are similar.
                        weight = closeness.coerceIn(0.15f, 0.9f),
                        ts = now,
                    ),
                )
            }
    }
}
