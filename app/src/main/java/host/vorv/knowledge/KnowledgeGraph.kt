package host.vorv.knowledge

/**
 * v0.8.0 — the non-linear brain's retrieval core (owner spec, 2026-11-09).
 *
 * A flat memory answers "which rows match this keyword". A KNOWLEDGE WEB
 * answers "what does this remind the agent of" — and that is what
 * [activate] computes:
 *
 *   1. SEED   — nodes whose topic/content share tokens with the message
 *               score salience·hits;
 *   2. SPREAD — one hop along edges adds 0.45·edgeWeight·seedScore, a
 *               second hop 0.15·edgeWeight·that gain: the porch-light
 *               question wakes the evening-routine node that never
 *               matched a single token;
 *   3. CUT    — keep the top [maxNodes] by activation, keep only edges
 *               between kept nodes, top [maxEdges].
 *
 * This is bounded spreading activation — the classical associative-memory
 * retrieval model, in ~100 lines of pure Kotlin. No mysticism, no
 * unimplementable claims: it is exactly as "non-linear" as a graph walk,
 * and it is unit-tested to behave that way.
 *
 * Salience DECAY ([decay]) is honest forgetting: a node unused for a week
 * loses 0.02/day (floor 0.05). Nodes the operator keeps coming back to
 * stay strong; stale trivia fades instead of polluting every prompt.
 */
object KnowledgeGraph {

    /** Pure in-memory node used by activation and prompt weaving. */
    data class Node(
        val id: String,
        val kind: String,
        val topic: String,
        val content: String,
        val salience: Float,
        val accessCount: Int,
    )

    /**
     * Pure in-memory edge. [ts] is when the association was learned or
     * refreshed; null means age unknown and the weight is used as stored.
     */
    data class Edge(
        val from: String,
        val to: String,
        val relation: String,
        val weight: Float,
        val ts: Long? = null,
    )

    /**
     * A pair of unrelated notes held together as a recombination candidate.
     * [closeness] is their meaning closeness: low means the notes are remote.
     */
    data class Recombination(val a: Node, val b: Node, val closeness: Float)

    /** The result of activation: the woken subgraph, strongest first. */
    data class Activation(
        val nodes: List<Node>,
        val edges: List<Edge>,
        /** id → activation score (for tests and the prompt's salience note). */
        val scores: Map<String, Float>,
        /** Unrelated notes held together for creative recombination. */
        val recombinations: List<Recombination> = emptyList(),
    )

    /** One associative path from a seed note to another note. */
    data class RelationPath(
        val seedId: String,
        val nodeId: String,
        /** Notes between seed and target; empty for a direct edge. */
        val viaIds: List<String>,
        /** Edge relations followed, in order. */
        val relations: List<String>,
        /** Product of edge weights along the path. */
        val weight: Float,
        val hops: Int,
    )

    private val STOPWORDS = setOf(
        "the", "and", "for", "are", "but", "not", "you", "all", "can", "her", "was",
        "one", "our", "out", "day", "get", "has", "him", "his", "how", "man", "new",
        "now", "old", "see", "two", "way", "who", "did", "its", "let", "she", "too",
        "use", "that", "with", "have", "this", "will", "your", "from", "they", "know",
        "want", "been", "good", "much", "some", "time", "very", "when", "come", "here",
        "just", "like", "long", "make", "many", "over", "such", "take", "than", "them",
        "well", "what", "about", "after", "again", "could", "every", "give",
        "into", "keep", "last", "made", "most", "never", "other", "right", "said",
        "same", "tell", "their", "there", "these", "thing", "think", "those", "where",
        "which", "while", "would", "please", "thanks", "okay", "yeah", "going",
    )

    /** Tokenize for matching: lowercase words, stopwords and 1-2 char fragments out. */
    fun tokenize(text: String): List<String> =
        text.lowercase()
            .split(Regex("[^a-z0-9']+"))
            .filter { it.length >= 3 && it !in STOPWORDS }
            .distinct()

    /**
     * Age-faded relation weight. MemoryBank-style exponential forgetting
     * R = exp(-t/S), with strength S longer for stronger edges; a floor keeps
     * an old link weak but recallable instead of deleting it.
     */
    private const val EDGE_FADE_FLOOR = 0.2f

    private fun agedWeight(edge: Edge, now: Long?): Float {
        val base = edge.weight.coerceIn(0f, 1f)
        val ts = edge.ts ?: return base
        if (now == null || now <= ts) return base
        val ageDays = (now - ts).toDouble() / 86_400_000.0
        val strengthDays = 30.0 * (0.5 + base)
        val retention = kotlin.math.exp(-ageDays / strengthDays).toFloat()
        return base * maxOf(EDGE_FADE_FLOOR, retention)
    }

    /**
     * Associative activation. Deterministic; empty when nothing wakes.
     */
    fun activate(
        message: String,
        nodes: List<Node>,
        edges: List<Edge>,
        maxNodes: Int = 12,
        maxEdges: Int = 10,
        /** Meaning closeness of each node to the message, from the stored vectors. */
        nearness: Map<String, Float> = emptyMap(),
        /** Clock for fading old edges; null uses stored weights unchanged. */
        now: Long? = null,
    ): Activation {
        if (nodes.isEmpty() || maxNodes <= 0) return Activation(emptyList(), emptyList(), emptyMap())

        val tokens = tokenize(message)
        if (tokens.isEmpty() && nearness.isEmpty()) {
            return Activation(emptyList(), emptyList(), emptyMap())
        }

        // 1. Seed: meaning nearness or direct word hits, times salience. A
        // close note wakes even when it shares no word with the message; an
        // exact identifier can still seed directly.
        val seed = HashMap<String, Float>()
        for (n in nodes) {
            val hits = if (tokens.isEmpty()) 0 else {
                val nodeTokens = (tokenize(n.topic) + tokenize(n.content)).toSet()
                tokens.count { it in nodeTokens }
            }
            val wakeByWord = if (hits > 0) n.salience * hits else 0f
            val near = (nearness[n.id] ?: 0f).coerceIn(0f, 1f)
            val wakeByNearness = if (near > 0f) n.salience * near else 0f
            // Hybrid evidence: when word and meaning both wake a note, both
            // count (dense + lexical fusion). Half of the weaker channel is
            // added so extra cues strengthen but do not dominate.
            val wake = when {
                wakeByWord > 0f && wakeByNearness > 0f -> {
                    val strong = maxOf(wakeByWord, wakeByNearness)
                    val weak = minOf(wakeByWord, wakeByNearness)
                    strong + 0.5f * weak
                }
                wakeByWord > 0f -> wakeByWord
                else -> wakeByNearness
            }
            if (wake > 0f) seed[n.id] = wake
        }
        if (seed.isEmpty()) return Activation(emptyList(), emptyList(), emptyMap())

        // 2. Spread: association carries activation across the web.
        // An edge is identified by its endpoints and relation, not by object
        // identity: two rows for the same relation are one association, and
        // the old `e2 === e` skip only caught the very same object, so a
        // duplicate walked the second hop twice (finding 24).
        fun key(e: Edge): String =
            "${minOf(e.from, e.to)}|${maxOf(e.from, e.to)}|${e.relation}"
        val uniqueEdges = edges.distinctBy { key(it) }
        val adjacency = HashMap<String, MutableList<Edge>>()
        val incident = HashMap<String, MutableSet<String>>()
        for (e in uniqueEdges) {
            val k = key(e)
            adjacency.getOrPut(e.from) { mutableListOf() }.add(e)
            if (e.to != e.from) adjacency.getOrPut(e.to) { mutableListOf() }.add(e)
            incident.getOrPut(e.from) { mutableSetOf() }.add(k)
            incident.getOrPut(e.to) { mutableSetOf() }.add(k)
        }
        // Synaptic scaling: a node with many incoming associations has its
        // spread gain normalised toward two links, so hubs do not saturate
        // recall while a specific one-link neighbour keeps full strength.
        fun fanInScale(id: String): Float {
            val degree = incident[id]?.size ?: 0
            return if (degree <= 2) 1f else 2f / degree
        }
        val scores = HashMap<String, Float>(seed)
        for ((seedId, seedScore) in seed) {
            val firstHop = HashSet<String>()
            for (e in adjacency[seedId].orEmpty()) {
                if (!firstHop.add(key(e))) continue
                val other = if (e.from == seedId) e.to else e.from
                val gain = 0.45f * agedWeight(e, now) * seedScore * fanInScale(other)
                scores[other] = (scores[other] ?: 0f) + gain
                // Second hop from the first-hop node.
                val secondHop = HashSet<String>()
                for (e2 in adjacency[other].orEmpty()) {
                    if (e2 === e || key(e2) == key(e)) continue
                    val third = if (e2.from == other) e2.to else e2.from
                    if (seed.containsKey(third)) continue // already seeded
                    if (!secondHop.add(key(e2))) continue
                    scores[third] = (scores[third] ?: 0f) +
                        0.15f * agedWeight(e2, now) * gain * fanInScale(third)
                }
            }
        }

        // 3. Cut: top nodes; edges only between kept nodes; deterministic order.
        val kept = nodes
            .filter { (scores[it.id] ?: 0f) > 0f }
            .sortedWith(compareByDescending<Node> { scores[it.id] ?: 0f }.thenBy { it.id })
            .take(maxNodes)
        val keptIds = kept.map { it.id }.toSet()
        val keptEdges = edges
            .filter { it.from in keptIds && it.to in keptIds }
            .sortedWith(compareByDescending<Edge> { it.weight }.thenBy { it.from }.thenBy { it.to })
            .take(maxEdges)
        return Activation(kept, keptEdges, scores.filterKeys { it in keptIds })
    }

    /**
     * Follow weighted links from [seeds] up to [maxHops] hops. Returns direct
     * neighbours and notes reached through other notes, each with the path's
     * relations, the notes it went through, and its combined weight. One best
     * path per target is kept; a seed is never returned as its own relation.
     */
    fun relationPaths(
        seeds: Collection<String>,
        edges: List<Edge>,
        maxHops: Int = 2,
        maxResults: Int = 50,
        /** Clock for fading old edges; null uses stored weights unchanged. */
        now: Long? = null,
    ): List<RelationPath> {
        if (seeds.isEmpty() || edges.isEmpty() || maxHops <= 0 || maxResults <= 0) return emptyList()
        val seedSet = seeds.toCollection(LinkedHashSet())
        val adjacency = HashMap<String, MutableList<Edge>>()
        val seen = HashSet<String>()
        for (e in edges) {
            val key = "${minOf(e.from, e.to)}|${maxOf(e.from, e.to)}|${e.relation}"
            if (!seen.add(key)) continue
            adjacency.getOrPut(e.from) { mutableListOf() }.add(e)
            if (e.to != e.from) adjacency.getOrPut(e.to) { mutableListOf() }.add(e)
        }
        data class Walk(
            val nodeId: String,
            val via: List<String>,
            val relations: List<String>,
            val weight: Float,
            val hops: Int,
        )
        fun better(a: Walk, b: Walk): Boolean {
            if (a.weight != b.weight) return a.weight > b.weight
            if (a.hops != b.hops) return a.hops < b.hops
            val av = a.via.joinToString("/")
            val bv = b.via.joinToString("/")
            if (av != bv) return av < bv
            return a.relations.joinToString("/") < b.relations.joinToString("/")
        }
        val out = mutableListOf<RelationPath>()
        for (seed in seedSet) {
            val best = HashMap<String, Walk>()
            val queue = ArrayDeque<Walk>()
            fun consider(w: Walk) {
                val previous = best[w.nodeId]
                if (previous == null || better(w, previous)) best[w.nodeId] = w
            }
            for (e in adjacency[seed].orEmpty()) {
                val other = if (e.from == seed) e.to else e.from
                if (other == seed || other in seedSet) continue
                val w = Walk(other, emptyList(), listOf(e.relation), agedWeight(e, now), 1)
                consider(w)
                if (maxHops > 1) queue.add(w)
            }
            while (queue.isNotEmpty()) {
                val cur = queue.removeFirst()
                if (cur.hops >= maxHops) continue
                val visited = seedSet + cur.via + cur.nodeId
                for (e in adjacency[cur.nodeId].orEmpty()) {
                    val other = if (e.from == cur.nodeId) e.to else e.from
                    if (other in visited) continue
                    val next = Walk(
                        nodeId = other,
                        via = cur.via + cur.nodeId,
                        relations = cur.relations + e.relation,
                        weight = cur.weight * agedWeight(e, now),
                        hops = cur.hops + 1,
                    )
                    consider(next)
                    if (next.hops < maxHops) queue.add(next)
                }
            }
            best.values.forEach { w ->
                out += RelationPath(seed, w.nodeId, w.via, w.relations, w.weight, w.hops)
            }
        }
        return out
            .sortedWith(
                compareBy<RelationPath> { it.hops }
                    .thenByDescending { it.weight }
                    .thenBy { it.seedId }
                    .thenBy { it.nodeId },
            )
            .take(maxResults)
    }

    /**
     * Honest forgetting: -0.02/day after [graceDays] idle, floor 0.05.
     * Called lazily when the learner re-reads a node, never in a hot loop.
     */
    fun decay(salience: Float, lastAccessedAt: Long?, now: Long, graceDays: Int = 7): Float {
        if (lastAccessedAt == null) return salience
        val idleDays = ((now - lastAccessedAt) / 86_400_000L).toInt()
        if (idleDays <= graceDays) return salience
        return maxOf(0.05f, salience - 0.02f * (idleDays - graceDays))
    }

    /**
     * Recombination across unrelated notes: return up to [maxPairs] remote
     * pairs. An active pair is chosen first when both notes are already
     * awake; otherwise an awake note is paired with a remote note from the
     * pool. Only notes with stored vectors and meaning closeness at or below
     * [maxCloseness] qualify. This is a candidate pairing, never an invented
     * fact: the caller carries both real notes side by side.
     */
    fun recombine(
        active: List<Node>,
        pool: List<Node>,
        vectors: Map<String, FloatArray>,
        maxPairs: Int = 2,
        maxCloseness: Float = 0.25f,
    ): List<Recombination> {
        if (active.isEmpty() || pool.isEmpty() || maxPairs <= 0) return emptyList()
        val poolById = LinkedHashMap<String, Node>()
        for (n in pool) poolById[n.id] = n
        val activeIds = active.mapTo(HashSet()) { it.id }
        val usedTargets = HashSet<String>()
        val seenPairs = HashSet<String>()
        val out = mutableListOf<Recombination>()

        fun pairKey(a: String, b: String): String =
            if (a <= b) "$a|$b" else "$b|$a"

        fun closeness(a: Node, b: Node): Float? {
            val va = vectors[a.id] ?: return null
            val vb = vectors[b.id] ?: return null
            if (va.isEmpty() || va.size != vb.size) return null
            return cosine(va, vb)
        }

        // Two awake notes that are remote from each other first.
        for (i in active.indices) {
            if (out.size >= maxPairs) break
            val a = active[i]
            for (j in i + 1 until active.size) {
                if (out.size >= maxPairs) break
                val b = active[j]
                if (a.id == b.id) continue
                val key = pairKey(a.id, b.id)
                if (key in seenPairs) continue
                val c = closeness(a, b) ?: continue
                if (c <= maxCloseness) {
                    seenPairs += key
                    out += Recombination(a, b, c)
                }
            }
        }

        // Then pair an awake note with a remote note from the wider pool.
        for (a in active) {
            if (out.size >= maxPairs) break
            if (a.id in usedTargets) continue
            val candidates = poolById.values
                .filter { it.id !in activeIds && it.id !in usedTargets && it.id != a.id }
                .mapNotNull { b -> closeness(a, b)?.let { c -> b to c } }
                .filter { it.second <= maxCloseness }
                .sortedWith(
                    compareBy<Pair<Node, Float>> { it.second }
                        .thenByDescending { it.first.salience }
                        .thenBy { it.first.id },
                )
            val chosen = candidates.firstOrNull() ?: continue
            val key = pairKey(a.id, chosen.first.id)
            if (!seenPairs.add(key)) continue
            usedTargets += chosen.first.id
            out += Recombination(a, chosen.first, chosen.second)
        }
        return out
    }

    private fun cosine(a: FloatArray, b: FloatArray): Float {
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
        return (dot / (kotlin.math.sqrt(na) * kotlin.math.sqrt(nb))).toFloat()
    }

    /**
     * Keyword overlap between two texts, normalized 0..1. Kept as the word
     * fallback when the meaning index is off or unavailable.
     */
    fun relatedness(a: String, b: String): Float {
        val ta = tokenize(a).toSet()
        val tb = tokenize(b).toSet()
        if (ta.isEmpty() || tb.isEmpty()) return 0f
        val shared = ta.intersect(tb).size
        return shared.toFloat() / maxOf(ta.size, tb.size)
    }
}
