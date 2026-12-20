package host.vorv.knowledge

import host.vorv.data.dao.KnowledgeDao
import host.vorv.data.dao.KnowledgeGraphDao
import host.vorv.data.entity.KnowledgeEdgeEntity
import host.vorv.data.entity.KnowledgeEntry
import host.vorv.data.entity.KnowledgeNodeEntity
import host.vorv.data.entity.OperatorProfileEntity

/**
 * v0.8.0 — the learning half of the knowledge web (owner spec, 2026-11-09):
 * "It should learn from every chat, project, every experience, and
 * interaction."
 *
 * Two pure pieces and one thin DB piece:
 *
 *  - [MemoryExtractor] (pure, unit-tested) mines every user message for
 *    preferences, facts, and the operator's own identity — no LLM call,
 *    no invented content: a node is only created from words the operator
 *    actually wrote;
 *  - [MemoryExtractor.fromOutcome] turns each finished task into a lesson
 *    node (what was asked, whether it worked, which tools carried it);
 *  - [MemoryLearner] (suspend, DAO-backed) writes nodes, de-duplicates by
 *    topic (a re-learned fact STRENGTHENS the node instead of stacking a
 *    copy), and wires `related` edges by meaning nearness (keyword overlap is
 *    kept only as fallback when the meaning index is off or unavailable) plus
 *    one `recombines` edge to a remote note — that is what makes the memory a
 *    WEB instead of a list.
 *
 * Honest limits, stated where they belong: this is heuristic learning —
 * pattern extraction, not comprehension. It catches "I prefer X", "remember
 * that Y", "my name is Z", and task outcomes. It does NOT read minds, and
 * it never writes a node whose content did not literally come from the
 * operator or a real task record. The MEMORY_LEARNER_ENABLED flag exists
 * so the operator can turn auto-learning off entirely (loyalty includes
 * obedience).
 */
object MemoryExtractor {

    /** A mined memory candidate, pre-persistence. */
    data class Candidate(
        val kind: String,      // "preference" | "fact" | "lesson" | "operator"
        val topic: String,
        val content: String,
        val salience: Float,
    )

    private val OPERATOR_PATTERNS = listOf(
        // Explicit: "my name is ...", "call me ..." — any case, names as typed.
        // A-131: the name capture must stop at the sentence that follows it.
        // "call me Ash from now on" used to capture "Ash from now on"; take(2)
        // then stored "Ash from" as the owner's name.
        Regex(
            """(?:my name is|call me)\s+([a-z][a-z0-9' -]{0,29}?)""" +
                """(?=\s+(?:from now on|from here on|please|thanks|thank you|and|but|so|when|if|now)\b""" +
                """|[,.!?;]|$)""",
            RegexOption.IGNORE_CASE,
        ),
        // "I am"/"I'm" is only an introduction when a capitalised name follows.
        // The old pattern also read "I am trying to build it" as the name
        // "trying to" and "I'm not sure" as "not sure" (finding 25).
        Regex("""\b(?:I am|I'm)\s+([A-Z][a-z]{1,20})\b"""),
    )
    private val PREFERENCE_PATTERNS = listOf(
        Regex("""i (?:prefer|like|want|always|never)\b[^.!?\n]{3,120}""", RegexOption.IGNORE_CASE),
    )
    private val REMEMBER_PATTERN =
        Regex("""(?:remember(?: this)?(?: that)?|don't forget(?: that)?)[:\s]+([^.!?\n]{3,200})""", RegexOption.IGNORE_CASE)

    /** Short label from a sentence: first four informative words, dashed. */
    fun topicFrom(text: String): String =
        KnowledgeGraph.tokenize(text).take(4).joinToString("-").ifEmpty { "note" }

    /**
     * Mine ONE user message. At most one operator + one preference + one
     * fact per message keeps the graph from exploding on chatty days.
     */
    fun fromUserMessage(text: String): List<Candidate> {
        val out = mutableListOf<Candidate>()
        val trimmed = text.trim()
        if (trimmed.length < 8) return out

        for (rx in OPERATOR_PATTERNS) {
            val m = rx.find(trimmed) ?: continue
            val name = m.groupValues[1].trim().trim('\'').split(Regex("\\s+")).take(2)
                .joinToString(" ")
            if (name.isBlank()) continue
            out.add(
                Candidate(
                    kind = "operator",
                    topic = "operator",
                    content = "The operator's name is $name.",
                    salience = 1.0f,
                )
            )
            break
        }
        for (rx in PREFERENCE_PATTERNS) {
            val m = rx.find(trimmed) ?: continue
            val pref = m.value.trim().replace(Regex("\\s+"), " ")
            out.add(
                Candidate(
                    kind = "preference",
                    topic = topicFrom(pref),
                    content = pref.replaceFirstChar { it.uppercase() },
                    salience = 0.8f,
                )
            )
            break
        }
        REMEMBER_PATTERN.find(trimmed)?.let { m ->
            val fact = m.groupValues[1].trim().replace(Regex("\\s+"), " ")
            if (fact.length >= 4) {
                out.add(
                    Candidate(
                        kind = "fact",
                        topic = topicFrom(fact),
                        content = "Operator taught: $fact.",
                        salience = 0.9f,
                    )
                )
            }
        }
        return out
    }

    /**
     * A finished task becomes a lesson node. Content is assembled ONLY
     * from the real task record — prompt, outcome, tools — never invented.
     */
    fun fromOutcome(
        prompt: String,
        ok: Boolean,
        toolNames: List<String>,
        iterations: Int,
    ): Candidate? {
        val p = prompt.trim()
        if (p.length < 8) return null
        val tools = if (toolNames.isEmpty()) "no tools" else toolNames.distinct().take(5).joinToString(", ")
        val outcome = if (ok) "completed" else "failed"
        return Candidate(
            kind = "lesson",
            topic = topicFrom(p),
            content = "Task \"${p.take(120)}\" $outcome after $iterations iteration(s), tools: $tools.",
            salience = if (ok) 0.45f else 0.65f, // failures are worth remembering harder
        )
    }
}

/** Reads/writes the web. Every public call is safe to wrap in runCatching. */
class MemoryLearner(
    private val dao: KnowledgeGraphDao,
    /**
     * The flat memory `memory_recall` reads. When present, a correction is
     * written here as a superseding row; when absent (older tests), the web
     * alone is updated exactly as before.
     */
    private val knowledgeDao: KnowledgeDao? = null,
    /** Meaning nearness/recombination for the web. Null = word fallback only. */
    private val webMeaning: KnowledgeWebMeaning? = null,
) {

    /** Learn from one user chat message. Returns the ids it wrote/touched. */
    suspend fun ingestUserMessage(text: String, now: Long = System.currentTimeMillis()): List<String> {
        val written = mutableListOf<String>()

        // An explicit forget is neither a new preference nor a fact. It retires
        // the memory it names — in both stores — and returns. Even when it
        // resolves nothing, the sentence must not be mined by the extractor: a
        // request to forget is not something to remember.
        val forget = MemoryForgetting.parse(text)
        if (forget != null && knowledgeDao != null) {
            return retire(forget, now)
        }

        // A correction is not a new preference and not a duplicate fact: it is
        // a replacement with a named predecessor. Return after writing it so
        // the same sentence does not also become a preference node.
        val correction = MemoryCorrections.parse(text)
        if (correction != null && knowledgeDao != null) {
            val target = resolveCorrectionTarget(correction)
            val id = java.util.UUID.randomUUID().toString()
            knowledgeDao.upsert(
                KnowledgeEntry(
                    id = id,
                    ts = now,
                    topic = correction.topic,
                    content = correction.content,
                    source = "user-correction",
                    citationType = "memory",
                    citationRef = id,
                    confidence = 0.95f,
                    supersedesId = target?.id,
                )
            )
            written.add(id)

            // The associative web learns it too, and an edge records what it
            // contradicts. A missing graph node is not an error: the flat row
            // above already carries the supersession link.
            val nodeId = write(
                MemoryExtractor.Candidate(
                    kind = "correction",
                    topic = correction.topic,
                    content = correction.content,
                    salience = 0.95f,
                ),
                source = "user-correction",
                now = now,
            )
            val graphTarget = dao.search(correction.targetQuery, 5).firstOrNull()
            if (nodeId != null && graphTarget != null && graphTarget.id != nodeId) {
                dao.upsertEdge(
                    KnowledgeEdgeEntity(
                        fromId = nodeId,
                        toId = graphTarget.id,
                        relation = "contradicts",
                        weight = 0.9f,
                        ts = now,
                    )
                )
            }
            return written
        }

        val candidates = MemoryExtractor.fromUserMessage(text)
        for (c in candidates) write(c, source = "chat-learned", now = now)?.let { written.add(it) }
        return written
    }

    /**
     * Finds the live row a correction is replacing. It must share at least one
     * content token with the correction's subject or named old value; a bare
     * substring match is not enough to replace somebody's memory.
     */
    private suspend fun resolveCorrectionTarget(c: MemoryCorrections.Correction): KnowledgeEntry? {
        val kd = knowledgeDao ?: return null
        val queries = listOf(c.targetQuery, c.topic.replace('-', ' '))
            .filter { it.isNotBlank() }
            .distinct()
        val candidates = queries
            .flatMap { q -> runCatching { kd.searchLike(q, 20) }.getOrDefault(emptyList()) }
            .distinctBy { it.id }
            .filter { runCatching { kd.supersededBy(it.id) }.getOrNull() == null }
        if (candidates.isEmpty()) return null

        val wanted = (KnowledgeGraph.tokenize(c.targetQuery) +
            KnowledgeGraph.tokenize(c.oldValue ?: "")).toSet()
        return candidates
            .map { e ->
                val have = (KnowledgeGraph.tokenize(e.topic) + KnowledgeGraph.tokenize(e.content)).toSet()
                e to wanted.count { it in have }
            }
            .filter { it.second > 0 }
            .maxByOrNull { it.second }
            ?.first
    }

    /**
     * Explicit forget, applied to both memory stores.
     *
     * The request must share at least two informative tokens with a row, and
     * its best match must be unique: "forget the password" with two password
     * rows retires neither rather than guessing which one the operator meant.
     * The rows are kept (audit); [KnowledgeDao.forget] and
     * [KnowledgeGraphDao.forgetNode] only mark them.
     */
    private suspend fun retire(req: MemoryForgetting.Request, now: Long): List<String> {
        val wanted = KnowledgeGraph.tokenize(req.statement).toSet()
        if (wanted.size < 2) return emptyList()
        val retired = mutableListOf<String>()

        val kd = knowledgeDao
        if (kd != null) {
            val best = uniqueBest(kd.activeRecent(200), wanted, { it.id }, { "${it.topic} ${it.content}" })
            if (best != null) {
                kd.forget(best, now)
                retired.add(best)
            }
        }
        val node = uniqueBest(dao.recentNodes(200), wanted, { it.id }, { "${it.topic} ${it.content}" })
        if (node != null) {
            dao.forgetNode(node, now)
            retired.add(node)
        }
        return retired
    }

    /**
     * The single best row with at least two shared informative tokens, or null
     * when there is no such row or the top two tie.
     */
    private fun <T> uniqueBest(
        rows: List<T>,
        wanted: Set<String>,
        id: (T) -> String,
        text: (T) -> String,
    ): String? {
        val scored = rows
            .map { id(it) to KnowledgeGraph.tokenize(text(it)).count { t -> t in wanted } }
            .filter { it.second >= 2 }
            .sortedByDescending { it.second }
        val best = scored.firstOrNull() ?: return null
        if (scored.size > 1 && scored[1].second == best.second) return null
        return best.first
    }

    /** Learn from one finished task. */
    suspend fun ingestOutcome(
        prompt: String,
        ok: Boolean,
        toolNames: List<String>,
        iterations: Int,
        now: Long = System.currentTimeMillis(),
    ): String? {
        val c = MemoryExtractor.fromOutcome(prompt, ok, toolNames, iterations) ?: return null
        return write(c, source = "task-outcome", now = now)
    }

    /**
     * Write one candidate: dedup by topic (strengthen, don't stack), wire
     * up to three `related` edges by keyword overlap, special-case the
     * operator profile. Returns the node id, or null for a no-op.
     */
    private suspend fun write(c: MemoryExtractor.Candidate, source: String, now: Long): String? {
        if (c.kind == "operator") {
            val name = c.content.removePrefix("The operator's name is ").removeSuffix(".").trim()
            if (name.isBlank()) return null
            dao.upsertOperator(
                OperatorProfileEntity(
                    id = "operator",
                    name = name,
                    learnedFrom = source,
                    updatedAt = now,
                )
            )
            // The operator node itself: single, always salient.
            val existing = dao.operatorNode()
            val node = existing?.copy(
                content = c.content,
                salience = 1.0f,
                lastAccessedAt = now,
                accessCount = existing.accessCount + 1,
            ) ?: KnowledgeNodeEntity(
                kind = "operator",
                topic = "operator",
                content = c.content,
                source = "operator",
                citationType = "memory",
                citationRef = "operator",
                salience = 1.0f,
                accessCount = 1,
                lastAccessedAt = now,
            )
            dao.upsertNode(node)
            return node.id
        }

        // Dedup: same kind+topic → strengthen and refresh instead of a copy.
        val existing = dao.search(c.topic, limit = 20)
            .firstOrNull { it.kind == c.kind && it.topic == c.topic }
        if (existing != null) {
            val salience = KnowledgeGraph.decay(existing.salience, existing.lastAccessedAt, now)
                .coerceAtMost(1f) + 0.1f
            dao.touch(
                existing.id,
                salience = salience.coerceAtMost(1f),
                ts = now,
            )
            return existing.id
        }

        val id = java.util.UUID.randomUUID().toString()
        val node = KnowledgeNodeEntity(
            id = id,
            ts = now,
            kind = c.kind,
            topic = c.topic,
            content = c.content,
            source = source,
            citationType = "memory",
            citationRef = id,
            salience = c.salience,
            accessCount = 0,
            lastAccessedAt = now,
        )
        dao.upsertNode(node)

        // Association by nearness: wire `related` edges by meaning closeness and
        // one `recombines` edge across unrelated notes. If the meaning index is
        // off or unavailable, the old keyword-overlap wiring below is the honest
        // fallback.
        if (webMeaning != null) {
            try {
                webMeaning.linkNode(node)
                return id
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                // Fall through to the word-based edges.
            }
        }

        // Wire `related` edges to the most-related existing nodes (max 3).
        // recentNodes alone meant any node older than the newest 200 could
        // never gain an edge, so the web stopped growing (finding 26). The
        // candidate's own tokens are used to look further back.
        val pool = LinkedHashMap<String, KnowledgeNodeEntity>()
        dao.recentNodes(200).forEach { pool[it.id] = it }
        // Every informative token, not an arbitrary first six: a shared word
        // later in the sentence must still find its old node.
        for (token in KnowledgeGraph.tokenize("${c.topic} ${c.content}")) {
            runCatching { dao.search(token, 50) }.getOrDefault(emptyList())
                .forEach { pool[it.id] = it }
        }
        val neighbors = pool.values
            .filter { it.id != id }
            .map { it to KnowledgeGraph.relatedness("${it.topic} ${it.content}", "${c.topic} ${c.content}") }
            .filter { it.second >= 0.15f }
            .sortedByDescending { it.second }
            .take(3)
        for ((n, strength) in neighbors) {
            dao.upsertEdge(
                KnowledgeEdgeEntity(
                    fromId = id,
                    toId = n.id,
                    relation = "related",
                    weight = strength.coerceIn(0.15f, 0.9f),
                    ts = now,
                )
            )
        }
        return id
    }
}
