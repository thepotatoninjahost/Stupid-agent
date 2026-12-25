package host.vorv.appbuild

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import host.vorv.llm.provider.ProviderPool
import host.vorv.llm.provider.ProviderRegistry

/**
 * Which brain writes the app, in the order worth trying.
 *
 * The default is the free NVIDIA endpoint's 550B model: 550B total, 55B active,
 * 1M context, and its page names tool calling. It is still only a candidate
 * until it answers here, so [AppJob] proves the id with a `/models` read and one
 * real tool call before using it, and falls back loudly when that proof fails.
 *
 * The owner pays nothing. Every route is a free door from [ProviderRegistry];
 * when none has a key, the job stops and says so.
 */
object AppBuildModel {

    const val PRIMARY = "nvidia/nemotron-3-ultra-550b-a55b"

    val FALLBACKS = listOf(
        // Live on the owner's NVIDIA key on 2026-12-20; tried before the
        // retired 49B suggestion so an app job does not stop on the big model.
        "nvidia/nemotron-3.5-lightning-30b-a3b",
        "nvidia/llama-3.3-nemotron-super-49b-v1",
    )

    data class Route(val label: String, val baseUrl: String, val model: String, val key: String)

    /** The routes with a key, best first; the selected route first, then NVIDIA's
     *  two fallbacks and the rest of the pool. */
    fun routes(
        selectedRoutes: List<Route> = emptyList(),
        keyFor: (String) -> String,
    ): List<Route> {
        val out = mutableListOf<Route>()
        // The owner's selected provider may be Custom, whose key is saved under
        // "custom", not a preset id. Include that real route first so an app
        // request does not stop with "no free model key is saved" while the
        // selected provider has a working key.
        out += selectedRoutes
        val nvidia = ProviderRegistry.byId("nvidia")
        val nvidiaKey = keyFor("nvidia").trim()
        if (nvidia != null && nvidiaKey.isNotEmpty()) {
            for (model in listOf(PRIMARY) + FALLBACKS) {
                out += Route("${nvidia.label} · $model", nvidia.baseUrl, model, nvidiaKey)
            }
        }
        for (provider in ProviderPool.providers()) {
            if (provider.id == "nvidia") continue
            if (!ProviderPool.addressUsable(provider)) continue
            val key = keyFor(provider.id).trim()
            if (key.isEmpty()) continue
            val model = provider.defaultModel.ifBlank {
                provider.suggestions.firstOrNull { !ProviderRegistry.isRemovedModelId(it) }.orEmpty()
            }
            if (model.isBlank()) continue
            out += Route("${provider.label} · $model", provider.baseUrl, model, key)
        }
        // Order 11: the keyless Kilo door reaches an app job through
        // selectedRoutes (ProviderPool.routesFor(..., includeKeyless = true)),
        // already last after every keyed door. AppJob resolves its provider so
        // CloudLlm sends no Authorization header. A keyed-only list still never
        // invents a keyless route, so existing tests and callers keep that
        // contract.
        return out.distinctBy { "${it.baseUrl}|${it.model}" }
    }

    /** The ids a provider lists, from the `/models` body. Empty when unreadable. */
    fun idsInModels(body: String): Set<String> {
        val parsed = try {
            JsonParser.parseString(body)
        } catch (e: Exception) {
            // Unreadable is an honest empty answer; the caller then fails the
            // proof and the next route is tried.
            return emptySet()
        }
        val root = parsed as? JsonObject ?: return emptySet()
        val data = root.getAsJsonArray("data") ?: return emptySet()
        return data.mapNotNull { item ->
            (item as? JsonObject)?.get("id")?.takeIf { it.isJsonPrimitive }?.asString
        }.toSet()
    }

    /**
     * True only when the reply carries a real tool call with a name. A model
     * that writes the call as prose did not pass: the build loop needs the call.
     */
    fun provesToolCall(body: String): Boolean {
        val parsed = try {
            JsonParser.parseString(body)
        } catch (e: Exception) {
            return false
        }
        val root = parsed as? JsonObject ?: return false
        val choices = root.getAsJsonArray("choices") ?: return false
        val message = choices.firstOrNull()?.asJsonObject?.getAsJsonObject("message") ?: return false
        val calls = message.getAsJsonArray("tool_calls") ?: return false
        return calls.any { call ->
            val function = (call as? JsonObject)?.getAsJsonObject("function") ?: return@any false
            function.get("name")?.takeIf { it.isJsonPrimitive }?.asString?.isNotBlank() == true
        }
    }

    /**
     * The card's line when a fallback answered: the model that answered, the
     * one that was tried first, and every refusal in between. A fallback shown
     * without the refusal would read as if the first model had worked.
     */
    fun fallbackNote(used: String, fellBackFrom: String, refusals: List<String>): String =
        "model proved: $used (fell back from $fellBackFrom). Refused: " +
            refusals.joinToString("; ")

    /** The one-line result the card and the log show. */
    fun proofLine(passed: Boolean, used: String, fellBackFrom: String? = null): String = when {
        passed && fellBackFrom == null -> "model proved: $used"
        passed -> "model proved: $used (fell back from $fellBackFrom)"
        else -> "no model proved: $used"
    }
}
