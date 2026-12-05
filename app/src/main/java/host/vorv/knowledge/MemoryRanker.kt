package host.vorv.knowledge

import host.vorv.data.entity.KnowledgeEntry
import kotlin.math.pow

/**
 * Orders memory candidates by what the evidence is actually worth, not by
 * insertion time.
 *
 * The old `memory_recall` used `ORDER BY ts DESC`, so a casual note typed
 * today beat a verified fact from last week. This ranker weighs four things:
 *
 *  - query overlap (topic and content tokens),
 *  - the row's own confidence,
 *  - the source's weight (user-taught and user-correction > memory_write >
 *    tool output > reflection),
 *  - recency, with a 30-day half-life.
 *
 * It is pure, deterministic, and has no Android or database dependency, so
 * the ordering can be tested without a device. The DAO still supplies the
 * candidate pool; this decides the order.
 */
object MemoryRanker {

    data class Ranked(val entry: KnowledgeEntry, val score: Float)

    private const val HALF_LIFE_DAYS = 30.0

    fun rank(
        entries: List<KnowledgeEntry>,
        query: String,
        now: Long,
        limit: Int,
    ): List<Ranked> {
        if (entries.isEmpty() || limit <= 0) return emptyList()
        val queryTokens = KnowledgeGraph.tokenize(query).toSet()
        return entries
            .map { Ranked(it, score(it, queryTokens, now)) }
            .sortedWith(
                compareByDescending<Ranked> { it.score }
                    .thenByDescending { it.entry.ts }
                    .thenBy { it.entry.id },
            )
            .take(limit)
    }

    fun score(entry: KnowledgeEntry, queryTokens: Set<String>, now: Long): Float {
        val topicTokens = KnowledgeGraph.tokenize(entry.topic).toSet()
        val entryTokens = topicTokens + KnowledgeGraph.tokenize(entry.content).toSet()
        val overlap = if (queryTokens.isEmpty()) {
            0f
        } else {
            queryTokens.count { it in entryTokens }.toFloat() / queryTokens.size
        }
        val topicHits = queryTokens.count { it in topicTokens }
        val ageDays = maxOf(0.0, (now - entry.ts) / 86_400_000.0)
        val recency = 0.5.pow(ageDays / HALF_LIFE_DAYS).toFloat()

        return (
            0.32f * overlap.coerceIn(0f, 1f) +
                0.26f * entry.confidence.coerceIn(0f, 1f) +
                0.24f * sourceWeight(entry.source) +
                0.18f * recency +
                if (topicHits > 0) 0.08f else 0f
            ).coerceIn(0f, 1.5f)
    }

    /**
     * How much a source is trusted when the operator did not say otherwise.
     * A correction outranks the row it corrects; a tool result outranks a
     * note the model wrote about itself.
     */
    fun sourceWeight(source: String): Float = when (source.lowercase()) {
        "user-taught", "user-correction", "operator" -> 1.0f
        "memory_write" -> 0.85f
        "web_fetch", "web_search", "browser_automate" -> 0.75f
        "python_exec", "shell", "js_exec" -> 0.75f
        "task-outcome" -> 0.65f
        "reflection" -> 0.6f
        else -> 0.55f
    }
}
