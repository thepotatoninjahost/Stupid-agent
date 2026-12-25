package host.vorv.knowledge

import host.vorv.data.VorvDatabase
import host.vorv.data.entity.KnowledgeNodeEntity

/**
 * 0.9.60 — one-time, idempotent read-side repair of memory written by older
 * builds.
 *
 * Two defects from older builds are repaired here at app start (and before the
 * first prompt is built):
 *
 *  1. STORED QUESTIONS: a pointed question ("No, where is my kayak stored?")
 *     was saved as a `user-correction` row and a `correction` node. Such a
 *     row is retired (marked forgotten, kept for audit), never deleted. A
 *     question-shaped correction node is retired the same way.
 *  2. MISSING MIRRORS: `memory_write` used to write only the flat `knowledge`
 *     table, so a fact taught on an older build never reached the knowledge
 *     web. Every active fact row without a node row of its own gets a mirror
 *     node under the SAME id. Existing and forgotten nodes are never
 *     overwritten, so a fact the owner forgot stays forgotten and a real fact
 *     is kept.
 *
 * Lesson / task-outcome nodes are NOT touched here. They stay saved and
 * active as before; only the prompt builder leaves them out.
 *
 * Idempotent: running it again writes nothing new.
 */
object KnowledgeWebRepair {

    data class Report(
        val retiredQuestions: Int,
        val mirroredFacts: Int,
    )

    suspend fun run(db: VorvDatabase, now: Long = System.currentTimeMillis()): Report {
        val knowledge = db.knowledgeDao()
        val graph = db.knowledgeGraphDao()
        var retiredQuestions = 0
        var mirrored = 0

        // 1. Retire stored question rows (user-correction rows whose content
        // is a question). The row stays in the table for audit.
        for (row in knowledge.activeAll()) {
            if (row.source == "user-correction" && MemoryCorrections.looksLikeQuestion(row.content)) {
                if (knowledge.forget(row.id, now) > 0) retiredQuestions++
            }
        }

        // 2. Forget question-shaped correction nodes only. They stay for
        // audit; active queries skip them.
        for (n in graph.activeNodes()) {
            val isQuestion = (n.kind == "correction" || n.source == "user-correction") &&
                MemoryCorrections.looksLikeQuestion(n.content)
            if (isQuestion) {
                if (graph.forgetNode(n.id, now) > 0) retiredQuestions++
            }
        }

        // 3. Mirror every active fact row that has no node row of its own.
        // nodeById includes forgotten rows on purpose: a forgotten node must
        // not be resurrected by the backfill.
        val liveNodes = graph.activeNodes()
        val signatures = liveNodes.mapTo(HashSet()) { signature(it.kind, it.topic, it.content) }
        for (row in knowledge.activeAll()) {
            if (MemoryCorrections.looksLikeQuestion(row.content)) continue
            if (graph.nodeById(row.id) != null) continue
            val kind = if (row.source == "user-correction") "correction" else "fact"
            if (!signatures.add(signature(kind, row.topic, row.content))) continue
            graph.upsertNode(
                KnowledgeNodeEntity(
                    id = row.id,
                    ts = row.ts,
                    kind = kind,
                    topic = row.topic,
                    content = row.content,
                    source = row.source.ifBlank { "memory_write" },
                    citationType = row.citationType.ifBlank { "memory" },
                    citationRef = row.id,
                    salience = 0.9f,
                    accessCount = 0,
                    lastAccessedAt = row.ts,
                )
            )
            mirrored++
        }
        return Report(retiredQuestions, mirrored)
    }

    private fun signature(kind: String, topic: String, content: String): String =
        "$kind\u0000$topic\u0000$content"
}
