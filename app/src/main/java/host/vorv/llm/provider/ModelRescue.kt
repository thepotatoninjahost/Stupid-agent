package host.vorv.llm.provider

/**
 * A model that answers HTTP 200 with no text is a dead end for that id, not a
 * broken key. The same is true when the provider's gateway answers "no such
 * model" for an id it still lists: on 2026-12-26 NVIDIA listed
 * `nvidia/nemotron-3-ultra-550b-a55b` and answered HTTP 404 when asked to run
 * it, and Setup left the owner with a red line telling him to pick a model by
 * hand. Nothing in the app should need that. This tries the ones the provider
 * actually lists, best coder first, and reports which one answered.
 */
object ModelRescue {

    /**
     * Enough to walk past a dead default and reach a live coder. NVIDIA's free
     * list holds a dozen chat ids; eight probes of 64 tokens run only when the
     * door refused the chosen model, and a 404 costs no tokens at all.
     */
    const val MAX_TRIES = 8

    /**
     * True for the failures that are about the model rather than the key: an
     * empty body under HTTP 200, a model that spent its whole allowance before
     * speaking, and a gateway that says it does not serve this id (404, a 400
     * that names the model or a degraded function, 410 retired). A wrong key
     * (401/403), a quota (402/429) or an outage (5xx) is not a reason to change
     * models.
     */
    fun isModelFault(e: Throwable?): Boolean = when (e) {
        is host.vorv.llm.ModelReplyException -> true
        is host.vorv.llm.LlmHttpException -> e.unknownModel || e.providerFault
        else -> false
    }

    /** Plain words for why the chosen model was replaced, for the line Setup shows. */
    fun faultReason(e: Throwable?): String = when (e) {
        is host.vorv.llm.LlmHttpException -> "answered HTTP ${e.code}"
        is host.vorv.llm.ModelReplyException -> "answered HTTP 200 with no text"
        else -> "did not answer"
    }

    /**
     * Ids that are not chat models at all. Probing a PII classifier or an
     * embedding endpoint as a coder wastes a try and can never succeed.
     */
    private val notChat = listOf(
        "embed", "rerank", "classifier", "guard", "pii", "safety",
        "moderation", "whisper", "riva", "tts", "asr", "parse",
    )

    /** Ids that read like a chat/instruct model, preferred over the rest. */
    private val chatMarkers = listOf(
        "nemotron", "instruct", "-it", "chat", "deepseek", "qwen", "llama",
        "gemma", "kimi", "minimax", "mistral", "gpt-oss",
    )

    /**
     * Best coder first (the same order chat uses), then chat-looking ids, then
     * coders, then whatever is left. A provider lists alphabetically, so
     * leaving the order alone would probe `bigcode/...` before a real coder.
     * Ties keep the provider's own order.
     */
    fun candidates(entries: List<ModelCatalog.Entry>, tried: Set<String>): List<String> =
        entries.asSequence()
            // #96: a provider that publishes no pricing block has an UNKNOWN
            // price, not a paid one. Filtering it out left such a provider with
            // no rescue candidates at all, so the rescue silently never ran.
            // Free is preferred; known-paid is still excluded.
            .filter { (it.free || !it.priceKnown) && !ProviderRegistry.isRemovedModelId(it.id) }
            .map { it.id }
            .filter { it.isNotBlank() && it !in tried }
            .distinct()
            .filterNot { id ->
                val lower = id.lowercase()
                notChat.any { lower.contains(it) }
            }
            .sortedWith(
                compareBy(
                    { CodingRanking.rankOf(it) },
                    { if (readsLikeChat(it)) 0 else 1 },
                    { if (it.contains("coder", ignoreCase = true)) 0 else 1 },
                ),
            )
            .take(MAX_TRIES)
            .toList()

    private fun readsLikeChat(id: String): Boolean {
        val lower = id.lowercase()
        return chatMarkers.any { lower.contains(it) }
    }

    /** [model] answered; [failed] is the id that did not. */
    data class Healed(val model: String, val reply: String, val failed: String)

    /**
     * Probes candidates until one answers. Null means none did, and the caller
     * keeps the original failure so nothing is hidden.
     */
    suspend fun heal(
        current: String,
        entries: List<ModelCatalog.Entry>,
        probe: suspend (String) -> Result<String>,
    ): Healed? {
        for (id in candidates(entries, setOf(current))) {
            val r = probe(id)
            if (r.isSuccess) return Healed(id, r.getOrThrow(), current)
        }
        return null
    }
}
