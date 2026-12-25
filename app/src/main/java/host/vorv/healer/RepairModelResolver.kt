package host.vorv.healer

import android.content.Context
import host.vorv.VorvApplication
import host.vorv.data.SecretsStore
import host.vorv.data.VorvPrefs
import host.vorv.llm.Llm
import host.vorv.llm.provider.BrainTarget
import host.vorv.llm.provider.CodingRanking
import host.vorv.llm.provider.ProviderChainLlm
import host.vorv.llm.provider.ProviderRegistry
import kotlinx.coroutines.flow.first

/**
 * Chooses the model that writes a self-repair patch: the configured cloud
 * provider chain (for example NVIDIA).
 *
 * The on-device coder model (OmniCoder-9B) was removed on 2026-12-25 by the
 * owner's decision, so there is no local route any more. Refusal is honest:
 * with no configured provider key, self-repair cannot run at all.
 */
object RepairModelResolver {

    const val NO_MODEL_MESSAGE =
        "No cloud provider has a key — self-repair needs a configured provider " +
            "such as NVIDIA. Nothing was changed."

    data class Resolved(
        val llm: Llm,
        val label: String,
    )

    suspend fun cloudRoutes(
        prefs: VorvPrefs,
        secrets: SecretsStore,
    ): List<ProviderChainLlm.Route> {
        val rawId = prefs.cloudProviderId.first()
        val providerId =
            if (ProviderRegistry.byId(rawId) == null) ProviderRegistry.DEFAULT_ID else rawId
        val savedBase = prefs.cloudBaseUrl.first()
        val savedModel = prefs.cloudCustomModel.first()
        val chosen = ProviderRegistry.byIdOrCustom(providerId, savedBase)
        val target = BrainTarget.resolveFor(savedBase, savedModel, providerId)
        val routes = ProviderChainLlm.routes(
            chosen = chosen,
            chosenBaseUrl = target.baseUrl,
            chosenModelId = target.modelId,
            keyFor = { secrets.keyFor(it.id) },
        )
        return rankRoutes(providerId, routes)
    }

    /**
     * The owner's rule — "the very best model for coding each and every time"
     * — must hold for self-repair too, not only for the chat send path.
     * `ProviderChainLlm.routes` builds the pool but leaves each door on its own
     * default model; the chat path upgrades those to the best free coder and
     * orders the doors best model first via [CodingRanking.prioritize]. Before
     * this, a repair used a weaker default (for example OpenRouter's generic
     * `openrouter/free` alias) while a chat turn on the same key used the 550B
     * coder. This is that same upgrade, applied to a repair.
     *
     * The owner's own custom address is left exactly as he set it up: he chose
     * that model himself and the ranking does not speak for it. This mirrors
     * `ProviderPool.routesFor`.
     */
    internal fun rankRoutes(
        providerId: String,
        routes: List<ProviderChainLlm.Route>,
    ): List<ProviderChainLlm.Route> =
        if (providerId == "custom") routes else CodingRanking.prioritize(routes)

    suspend fun resolve(
        context: Context,
        prefs: VorvPrefs?,
        secrets: SecretsStore?,
        cloudEngineFor: (List<ProviderChainLlm.Route>) -> Llm = { routes ->
            ProviderChainLlm(routes = routes)
        },
    ): Resolved? {
        val app = context as? VorvApplication
        val resolvedPrefs = prefs ?: app?.prefs
        val resolvedSecrets = secrets ?: app?.secrets
        if (resolvedPrefs != null && resolvedSecrets != null) {
            val routes = cloudRoutes(resolvedPrefs, resolvedSecrets)
            if (routes.isNotEmpty()) {
                val llm = cloudEngineFor(routes)
                return Resolved(llm = llm, label = llm.label)
            }
        }
        return null
    }
}
