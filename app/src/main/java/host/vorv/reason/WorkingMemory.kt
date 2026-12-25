package host.vorv.reason

/**
 * Task-scoped, bounded working memory (docs/PLAN-REASONING-CORE.md §7).
 *
 * It holds at most [MAX_ITEMS] active beliefs, ranked by
 *   0.5 * recency + 0.3 * salience + 0.2 * query overlap.
 * It is separate from the conversation and therefore survives history
 * compaction. Eviction removes the lowest-activation item.
 */
class WorkingMemory(
    val capacity: Int = MAX_ITEMS,
    private val now: () -> Long = System::currentTimeMillis,
) {
    data class Item(
        val key: String,
        val term: Term,
        val salience: Float,
        val lastUsedAt: Long,
        val accessCount: Int,
    )

    private val map = LinkedHashMap<String, Item>()

    val size: Int get() = synchronized(map) { map.size }

    fun items(): List<Item> = synchronized(map) { map.values.toList() }

    fun remember(
        term: Term,
        salience: Float = 0.8f,
        at: Long = now(),
    ): Item {
        synchronized(map) {
            val previous = map[term.key]
            val item = Item(
                key = term.key,
                term = term,
                salience = salience.coerceIn(0f, 1f),
                lastUsedAt = at,
                accessCount = (previous?.accessCount ?: 0) + 1,
            )
            map[term.key] = item
            if (map.size > capacity) {
                val victim = map.values.minWithOrNull(
                    compareBy<Item> { activation(it, "", at) }.thenByDescending { it.lastUsedAt },
                )
                if (victim != null && victim.key != term.key) map.remove(victim.key)
                else if (map.size > capacity) map.remove(map.keys.first())
            }
            return map[term.key] ?: item
        }
    }

    fun touch(term: Term, at: Long = now()): Item? = synchronized(map) {
        val previous = map[term.key] ?: return null
        val updated = previous.copy(lastUsedAt = at, accessCount = previous.accessCount + 1)
        map[term.key] = updated
        updated
    }

    fun activation(item: Item, query: String, at: Long = now()): Double {
        val ageMs = (at - item.lastUsedAt).coerceAtLeast(0L)
        val recency = 1.0 / (1.0 + ageMs / 60_000.0)
        val queryTokens = tokens(query)
        val itemTokens = tokens(
            "${item.term.subject} ${item.term.relation} ${item.term.objectValue}",
        )
        val overlap = if (queryTokens.isEmpty()) {
            0.0
        } else {
            queryTokens.count { it in itemTokens }.toDouble() / queryTokens.size
        }
        return 0.5 * recency + 0.3 * item.salience + 0.2 * overlap
    }

    fun ranked(query: String, at: Long = now()): List<Item> = synchronized(map) {
        map.values.sortedWith(
            compareByDescending<Item> { activation(it, query, at) }.thenBy { it.key },
        )
    }

    fun clear() = synchronized(map) { map.clear() }

    private fun tokens(text: String): Set<String> =
        text.lowercase()
            .split(Regex("[^a-z0-9']+"))
            .filter { it.length >= 3 && it !in STOPWORDS }
            .toSet()

    companion object {
        const val MAX_ITEMS = 64

        private val STOPWORDS = setOf(
            "the", "and", "for", "are", "but", "not", "you", "all", "can", "was",
            "one", "our", "out", "day", "get", "has", "him", "his", "how", "new",
            "now", "old", "see", "two", "way", "who", "did", "its", "let", "she",
            "too", "use", "that", "with", "have", "this", "will", "your", "from",
            "they", "know", "where", "what", "when", "which", "does", "live",
            "lives", "kept", "stored", "remember", "please", "about", "into",
        )
    }
}
