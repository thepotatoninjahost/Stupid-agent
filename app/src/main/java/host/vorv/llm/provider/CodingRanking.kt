package host.vorv.llm.provider

/**
 * Which coding model is best, in one list the owner controls.
 *
 * The owner's rule: "I want the very best model for coding each and every
 * time. If it's not the best coder, whatever I'm working on gets screwed up."
 * So the send path must put the strongest coding model that one of his keys
 * can actually reach *first*, and the next-strongest after it — never a weak
 * model that merely happens to be a provider's default.
 *
 * There is no automatic "best coder" signal on a phone, so "best" is this
 * ordered list of model-id families. The built-in order is the default; the
 * owner can move a family up or down in Setup, and that order is saved and
 * loaded at startup ([setOrder]). The first pattern that matches a model id
 * wins; lower means better; anything that matches nothing ranks last.
 *
 * [currentOrder] is process-wide because the send path, the Setup header and
 * Brain health all rank through this one object and must agree. The app sets it
 * from the saved preference before the pool is built; tests reset it.
 */
object CodingRanking {

    /** Below every listed model; an unrecognised id is never preferred over one we know. */
    const val UNKNOWN_RANK: Int = 1_000

    /** One ranked family: the id substring that matches it, and a plain name the owner can read. */
    private data class Entry(val match: String, val label: String)

    /**
     * Best coding model first. [Entry.match] is a lower-case substring of a model
     * id; [Entry.label] is the plain name Setup shows the owner. The order
     * reflects coding strength: 550B/ultra coder models, then DeepSeek, then
     * Qwen coder lines, then general strong models, then small or
     * unpredictable free aliases.
     */
    private val FAMILIES: List<Entry> = listOf(
        Entry("nemotron-3-ultra-550b", "NVIDIA Nemotron 3 Ultra 550B"),
        Entry("deepseek-v4.1", "DeepSeek V4.1"),
        Entry("deepseek-v3.1", "DeepSeek V3.1"),
        Entry("qwen3.8-27b", "Qwen 3.8 27B"),
        Entry("qwen3-coder", "Qwen 3 Coder"),
        Entry("qwen2.5-coder-32b", "Qwen 2.5 Coder 32B"),
        Entry("gemma-4-31b", "Gemma 4 31B"),
        Entry("nemotron-3.5-lightning-30b", "NVIDIA Nemotron 3.5 Lightning 30B"),
        Entry("llama-3.3-nemotron-super-49b", "Llama 3.3 Nemotron Super 49B"),
        Entry("gemini-3.8", "Gemini 3.8"),
        Entry("solar-mini-4-5", "Solar Mini 4.5"),
        Entry("llama-3.1-8b", "Llama 3.1 8B"),
    )

    /** The built-in order, used until the owner saves his own. */
    private val DEFAULT_ORDER: List<String> = FAMILIES.map { it.match }

    /** The order in force for this process; volatile so a background read sees a move. */
    @Volatile
    private var active: List<String> = DEFAULT_ORDER

    /** The stable ids that can be saved: the family match strings, in built-in order. */
    fun matchKeys(): List<String> = FAMILIES.map { it.match }

    /** The plain name for one family id, or the id itself if it is unknown. */
    fun labelFor(match: String): String =
        FAMILIES.firstOrNull { it.match == match }?.label ?: match

    /**
     * The order in force now, as family ids. This is what the send path ranks
     * by and what Setup edits.
     */
    fun currentOrder(): List<String> = active

    /**
     * Fill in a saved order: known ids in the given sequence, then any family the
     * saved list left out (so an older or truncated list never loses a model).
     */
    fun normalize(order: List<String>): List<String> {
        val known = FAMILIES.mapTo(HashSet()) { it.match }
        val seen = LinkedHashSet<String>()
        order.forEach { if (it in known) seen.add(it) }
        DEFAULT_ORDER.forEach { seen.add(it) }
        return seen.toList()
    }

    /** Apply a saved order (null or empty restores the built-in order). */
    fun setOrder(order: List<String>?) {
        active = if (order.isNullOrEmpty()) DEFAULT_ORDER else normalize(order)
    }

    /** Move a family one place up or down and return the resulting order. No-op at the ends. */
    fun move(match: String, up: Boolean): List<String> {
        val next = active.toMutableList()
        val at = next.indexOf(match)
        if (at < 0) return next
        val to = if (up) at - 1 else at + 1
        if (to !in next.indices) return next
        next[at] = next[to]
        next[to] = match
        active = next.toList()
        return active
    }

    /** Lower is better. An id that matches no known coding family ranks [UNKNOWN_RANK]. */
    fun rankOf(modelId: String): Int {
        val id = modelId.trim().lowercase()
        if (id.isEmpty()) return UNKNOWN_RANK
        val at = active.indexOfFirst { id.contains(it) }
        return if (at >= 0) at else UNKNOWN_RANK
    }

    /**
     * The order in force as plain names, best first — the list Setup shows the
     * owner.
     */
    fun displayOrder(): List<String> = active.map(::labelFor)

    /**
     * The best-ranked of [modelIds], keeping the original order as the
     * tie-breaker. Blank ids are ignored. Returns null when nothing usable is
     * given.
     */
    fun bestOf(modelIds: List<String>): String? =
        modelIds.withIndex()
            .filter { it.value.isNotBlank() }
            .minWithOrNull(
                compareBy<IndexedValue<String>> { rankOf(it.value) }.thenBy { it.index },
            )
            ?.value

    /**
     * A route whose primary model is the best-ranked one this door can serve,
     * with the rest kept as alternates in rank order. When the door offers
     * only one model this returns it unchanged.
     */
    internal fun bestRoute(route: ProviderChainLlm.Route): ProviderChainLlm.Route {
        val candidates = (listOf(route.modelId) + route.alternateModels)
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()
        val best = bestOf(candidates) ?: return route
        val others = candidates.filter { it != best }.sortedBy { rankOf(it) }
        if (best == route.modelId && others == route.alternateModels) return route
        val prefix = route.label.removeSuffix(route.modelId)
        return route.copy(
            modelId = best,
            label = prefix + best,
            alternateModels = others,
        )
    }

    /**
     * Every keyed route upgraded to this door's best-ranked model and ordered
     * best model first across all doors. The original order breaks ties, so two
     * doors serving the same top model keep their pool order.
     */
    internal fun prioritize(routes: List<ProviderChainLlm.Route>): List<ProviderChainLlm.Route> {
        if (routes.isEmpty()) return routes
        return routes.map { bestRoute(it) }
            .withIndex()
            .sortedWith(
                compareBy<IndexedValue<ProviderChainLlm.Route>> { rankOf(it.value.modelId) }
                    .thenBy { it.index },
            )
            .map { it.value }
    }
}
