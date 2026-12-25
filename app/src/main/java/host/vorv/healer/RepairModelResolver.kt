package host.vorv.healer

import android.content.Context
import host.vorv.VorvApplication
import host.vorv.data.SecretsStore
import host.vorv.data.VorvPrefs
import host.vorv.llm.Llm
import host.vorv.llm.LocalLlm
import host.vorv.llm.ModelChoice
import host.vorv.llm.ModelManager
import host.vorv.llm.provider.BrainTarget
import host.vorv.llm.provider.ProviderChainLlm
import host.vorv.llm.provider.ProviderRegistry
import host.vorv.tools.Attempt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

/**
 * Chooses the model that writes a self-repair patch.
 *
 * Order: the downloaded on-device coder model when present, otherwise the
 * configured cloud provider chain (for example NVIDIA). Refusal is honest
 * only when neither route can be reached.
 */
object RepairModelResolver {

    const val NO_MODEL_MESSAGE =
        "No coder model is downloaded and no cloud provider has a key — self-repair " +
            "needs an on-device coder model (OmniCoder-9B; Setup tab) or a configured " +
            "provider such as NVIDIA. Nothing was changed."

    data class Resolved(
        val llm: Llm,
        /** Non-null only when the caller owns a dedicated local engine to release. */
        val ownedLocal: LocalLlm?,
        val label: String,
    )

    /**
     * Safe lookup of the downloaded coder model. The native model manager can
     * be absent (JVM tests, a broken install); that means "no local model",
     * never a crash before the cloud route is considered.
     */
    suspend fun localRepairModelOrNull(): ModelChoice? = try {
        ModelManager.bestRepairModel()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Attempt.note("read the downloaded on-device coder model", e)
        null
    } catch (e: LinkageError) {
        Attempt.note("read the downloaded on-device coder model", e)
        null
    }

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
        return ProviderChainLlm.routes(
            chosen = chosen,
            chosenBaseUrl = target.baseUrl,
            chosenModelId = target.modelId,
            keyFor = { secrets.keyFor(it.id) },
        )
    }

    suspend fun resolve(
        context: Context,
        prefs: VorvPrefs?,
        secrets: SecretsStore?,
        localModel: ModelChoice?,
        cloudEngineFor: (List<ProviderChainLlm.Route>) -> Llm = { routes ->
            ProviderChainLlm(routes = routes)
        },
    ): Resolved? {
        val app = context as? VorvApplication
        if (localModel != null) {
            val repository = app?.modelRepository
            if (repository != null) {
                val handle = repository.acquireRepairEngine()
                handle.llm?.let { llm ->
                    return Resolved(
                        llm = llm,
                        ownedLocal = if (handle.owned) llm else null,
                        label = llm.label,
                    )
                }
            } else {
                val llm = LocalLlm(
                    context,
                    localModel,
                    ModelManager.repairLabel(localModel, "self-fix"),
                )
                return Resolved(llm = llm, ownedLocal = llm, label = llm.label)
            }
        }

        val resolvedPrefs = prefs ?: app?.prefs
        val resolvedSecrets = secrets ?: app?.secrets
        if (resolvedPrefs != null && resolvedSecrets != null) {
            val routes = cloudRoutes(resolvedPrefs, resolvedSecrets)
            if (routes.isNotEmpty()) {
                val llm = cloudEngineFor(routes)
                return Resolved(llm = llm, ownedLocal = null, label = llm.label)
            }
        }
        return null
    }
}
