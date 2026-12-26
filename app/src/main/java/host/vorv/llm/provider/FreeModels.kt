package host.vorv.llm.provider

/**
 * The owner's hard rule: "I only use free models. I do not pay for AI."
 *
 * So a paid model is never chosen, never offered as an alternate, and never
 * kept just because it was saved earlier. This is the one place that decides
 * what "free" means for the doors Vorv ships.
 *
 * The honest split:
 *
 *  - A door is "free" when it is a no-card free route — [Provider.freeTier].
 *    Every such key (NVIDIA, Groq, Gemini Flash, Cohere's trial key, Lightning,
 *    Kilo) runs on a free plan; with no payment method attached it
 *    answers with a rate-limit error (429/402), never a charge. So any model
 *    that door serves is used.
 *  - OpenRouter is the one exception: it is a prepaid marketplace, so the
 *    *model id* decides the cost. A paid id spends the owner's balance. Only
 *    zero-price ids pass — OpenRouter marks them with a `:free` suffix, and
 *    `openrouter/free` is its own alias. This gate is enforced from the id
 *    itself.
 *  - Hugging Face is NOT free: a free account gets no credits, so its router
 *    only answers after you buy credits (or hold a paid PRO plan). Per the
 *    owner's rule it is not used at all ([Provider.freeTier] is false).
 *  - The owner's own custom address is left to him; the app does not guess its
 *    price. It is the one deliberate exception.
 *  - The keyless doors (Kilo and Pollinations) need no key and serve free
 *    models only.
 */
object FreeModels {

    /**
     * True when the door itself costs nothing to use — the owner's own custom
     * address, a door that needs no key, or any no-card free-tier door.
     * Hugging Face is the single shipped door that is not free, so it is not
     * offered.
     */
    fun doorIsFree(providerId: String): Boolean {
        if (providerId == "custom") return true
        val provider = ProviderRegistry.byId(providerId) ?: return false
        return !provider.needsKey || provider.freeTier
    }

    /** True when [modelId] may be used at [providerId] without the owner paying. */
    fun isFree(providerId: String, modelId: String): Boolean {
        val id = modelId.trim()
        if (id.isEmpty()) return false
        if (providerId == "openrouter") {
            val lower = id.lowercase()
            return lower.endsWith(":free") || lower == "openrouter/free"
        }
        return doorIsFree(providerId)
    }

    /**
     * The first id in [candidates] that is free at [providerId], or null when
     * none is. Used to replace a saved paid id with a free one the door offers.
     */
    fun firstFree(providerId: String, candidates: List<String>): String? =
        candidates.asSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() && isFree(providerId, it) }
}
