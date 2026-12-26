package host.vorv.llm.provider

/**
 * Which engine a cloud request actually uses, decided in one place.
 *
 * Owner decision (2026-11): the default cloud route is the owner's Qwen3
 * Coder, and a blank address means that default. There is no hidden model
 * chain any more — one request goes to exactly one address and one model,
 * so a provider that answers "no such model" says so instead of being
 * silently replaced by a different family's id.
 */
object BrainTarget {

    /**
     * The default route a blank address resolves to. Owner order
     * (2026-12-15): NVIDIA's big free 550B model, not a router alias. It is a
     * FREE model on purpose: the owner will never pay for a model.
     */
    const val DEFAULT_BASE = "https://integrate.api.nvidia.com/v1"
    const val DEFAULT_MODEL = ProviderRegistry.NVIDIA_BIG_MODEL

    data class Engine(val baseUrl: String, val modelId: String)

    /**
     * Resolution rules, in this order, and nothing else:
     *  1. an address and a model → that route, unchanged;
     *  2. a blank address → [DEFAULT_BASE] + [DEFAULT_MODEL] ("the owner's
     *     default", whatever the model field says);
     *  3. an address and a blank model → [DEFAULT_MODEL] must NOT be sent to
     *     an address the owner chose (that provider may not serve it), so
     *     [refusal] reports it and this returns the blank id for callers that
     *     ask anyway.
     */
    fun resolve(baseUrl: String, model: String): Engine {
        val base = baseUrl.trim().trimEnd('/')
        val id = model.trim()
        return when {
            base.isBlank() -> Engine(DEFAULT_BASE, DEFAULT_MODEL)
            id.isBlank() -> Engine(base, "")
            else -> Engine(base, id)
        }
    }

    /**
     * The address a chosen provider uses when the owner typed none: that
     * provider's own preset, never another vendor's. An id with no preset
     * (a legacy or custom one) lands on the default route.
     *
     * 2026-12-26: a saved address that belongs to a DIFFERENT shipped door is
     * not an address for this one. The setup that produced the NVIDIA 404 in
     * the owner's screenshot showed NVIDIA's key and NVIDIA's 32-model list
     * while the probe could have been sent to whatever address was saved last
     * (the shared address box is rewritten on every provider switch). A door's
     * model at another door's address can only answer "no such model", so the
     * preset wins here. A shortened or moved form of this door's OWN address
     * (a missing `/v1`, Lightning's old `lightning.ai`) is repaired the same
     * way. An address on no shipped door's site is the owner's own and is kept.
     */
    fun baseFor(baseUrl: String, providerId: String): String {
        val saved = baseUrl.trim()
        val preset = ProviderRegistry.byId(providerId)?.baseUrl?.trim().orEmpty()
        if (saved.isBlank()) return preset.ifBlank { DEFAULT_BASE }
        // The owner's custom door has no preset to prefer; his address stands.
        if (preset.isBlank()) return saved
        if (sameSite(saved, preset)) return preset
        if (ProviderRegistry.allDoors().any { it.id != providerId && sameSite(saved, it.baseUrl) }) {
            return preset
        }
        return saved
    }

    /** Host names equal, or one a sub-domain of the other (`lightning.ai` / `platform.lightning.ai`). */
    private fun sameSite(a: String, b: String): Boolean {
        val ha = hostOf(a) ?: return false
        val hb = hostOf(b) ?: return false
        return ha == hb || ha.endsWith(".$hb") || hb.endsWith(".$ha")
    }

    private fun hostOf(url: String): String? =
        host.vorv.tools.Attempt
            .of("reading the host of \"$url\"") { java.net.URI(url).host }
            ?.trim()?.trimEnd('.')?.lowercase()
            ?.removePrefix("www.")
            ?.takeIf { it.isNotBlank() }

    /**
     * The model a chosen provider serves when the owner typed none. A saved
     * value from an older build is normalized here too: the old small NVIDIA
     * default becomes the big free model, and a removed id becomes blank so the
     * provider's own default takes over.
     */
    fun modelFor(model: String, providerId: String): String {
        val provider = ProviderRegistry.orDefault(providerId)
        val saved = ProviderRegistry.normalizeSavedModel(provider.id, model)
        return saved.ifBlank { provider.defaultModel }
    }

    /** [resolve] with the provider's own address and default model filled in. */
    fun resolveFor(baseUrl: String, model: String, providerId: String): Engine =
        resolve(baseFor(baseUrl, providerId), modelFor(model, providerId))

    /** Null when the engine can be built, otherwise the sentence to show. */
    fun refusal(baseUrl: String, model: String): String? {
        // H-5: Setup shows this before the user can save a cleartext address.
        ProviderUrl.rejectionReason(baseUrl)?.let { return it }
        val base = baseUrl.trim().trimEnd('/')
        if (base.isBlank()) return null // the default route is complete
        if (model.trim().isBlank()) {
            return "This provider needs a model name — Setup → Refresh list, then pick one."
        }
        return null
    }
}
