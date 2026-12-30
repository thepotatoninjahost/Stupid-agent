package host.vorv.llm

import okhttp3.OkHttpClient

/**
 * Single owner of the CLOUD engine lifecycle.
 *
 * This used to be ModelRepository and it also owned an on-device llama.cpp
 * engine (OmniCoder-9B, 5.31 GB, run through Qualcomm's GenieX NPU runtime).
 * The owner removed the on-phone model on 2026-12-25: the cloud brains are
 * smarter and more capable, and the model cost 5.31 GB of storage plus ~200 MB
 * of native libraries in the APK for a fallback that almost never ran.
 *
 * What is left is one job: build the provider chain the send path uses, from
 * the keys this phone actually has. Nothing here decides which brain answers —
 * BrainChoice does that — and nothing here silently swaps engines.
 */
class EngineRepository(
    /**
     * 0.9.51 test seam: the real HTTP client the cloud engine uses. Production
     * passes none, so CloudLlm's guarded shared client is used. The end-to-end
     * harness passes a plain client so it can reach a localhost server.
     */
    private val cloudClient: OkHttpClient? = null,
) {

    /** True while a kernel.run() is in flight. Set/cleared by AgentViewModel. */
    @Volatile
    var busy: Boolean = false
        private set

    fun markBusy(value: Boolean) {
        busy = value
    }

    /**
     * The engine for one task: every door this phone has a key for, in try
     * order, wrapped in [ProviderChainLlm] so a closed door is a detour and not
     * the end of the task. A blank address resolves to the owner's default.
     */
    fun engine(
        apiKey: String,
        baseUrl: String,
        customModel: String,
        providerFallbacks: List<host.vorv.llm.provider.ProviderChainLlm.Route> = emptyList(),
        onFailover: ((answeredBy: String, reason: String) -> Unit)? = null,
        // The pool's health table. ONE instance, owned by the ViewModel: a
        // fresh one per task forgot every rest time, so a used-up daily door
        // was knocked on again on the next send.
        router: host.vorv.llm.provider.ProviderRouter? = null,
    ): Llm {
        // #106: the chosen provider's key was required before the provider
        // chain was even built, so an owner whose key lives on a fallback
        // provider was refused although the chain had a working route.
        val chainHasKey = providerFallbacks.any {
            !it.keyless && it.baseUrl.isNotBlank() && it.modelId.isNotBlank()
        }
        if (!chainHasKey) {
            require(apiKey.isNotBlank()) {
                val doors = host.vorv.llm.provider.ProviderPool.providers()
                    .joinToString("; ") { "${it.label}: no key saved" }
                "Cloud mode needs a provider key — add one in Setup. Doors with no key: $doors."
            }
        }
        // One address, one model. A blank address is the owner's default;
        // an address with no model is refused before a request is built.
        val target = host.vorv.llm.provider.BrainTarget.resolve(baseUrl, customModel)
        return if (providerFallbacks.isNotEmpty()) {
            host.vorv.llm.provider.ProviderChainLlm(
                routes = providerFallbacks,
                router = router ?: host.vorv.llm.provider.ProviderRouter(),
                engineFor = { route ->
                    CloudLlm(
                        apiKey = route.apiKey,
                        baseUrl = route.baseUrl,
                        modelName = route.modelId,
                        client = cloudClient,
                        provider = host.vorv.llm.provider.ProviderRegistry.byId(route.providerId),
                        // 0.9.90: the engine's real window, so its own budget
                        // is the model's window and not a flat guess.
                        contextWindow = route.windowOf(route.modelId),
                    )
                },
            ).also { it.onFailover = onFailover }
        } else {
            host.vorv.llm.provider.BrainTarget.refusal(baseUrl, customModel)?.let {
                throw IllegalStateException(it)
            }
            CloudLlm(apiKey, target.baseUrl, target.modelId, client = cloudClient)
        }
    }
}
