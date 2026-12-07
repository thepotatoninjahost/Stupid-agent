package host.vorv.llm.provider

import host.vorv.llm.CloudLlm
import host.vorv.llm.Llm
import host.vorv.llm.LlmHttpException

/**
 * Gate 0: two independent providers, one of them broken, chat still answers.
 *
 * This walks the providers themselves, in the order [ProviderRouter] says is
 * worth trying, so a dead address, a refused key or an outage at the chosen
 * provider is a detour instead of the end of the task. One route is one
 * address and one model — there is no model walk any more.
 *
 * What it refuses to hide:
 *  - A request the provider says is malformed (400/422 that is not about the
 *    model id) is rethrown: every provider would say the same, and hopping
 *    would turn the owner's bug into silence.
 *  - Every failure is recorded in the router with its HTTP code and sentence,
 *    and [lastFailure] keeps the reason for the header and the episode log.
 *  - When a later provider answers, [answeredBy] names it, so the label the
 *    header shows is the provider that actually spoke, never the chosen one.
 *  - When every provider fails, the error names each one and why. "Nothing
 *    answered" is never reported as "something went wrong".
 */
class ProviderChainLlm(
    routes: List<Route>,
    private val router: ProviderRouter = ProviderRouter(),
    private val engineFor: (Route) -> Llm = { route ->
        CloudLlm(apiKey = route.apiKey, baseUrl = route.baseUrl, modelName = route.modelId)
    },
) : Llm {

    /**
     * One place a request can go. [label] is what the header shows, so it names
     * both the provider and the model: "OpenRouter · qwen/qwen3-coder-next".
     */
    data class Route(
        val providerId: String,
        val label: String,
        val baseUrl: String,
        val apiKey: String,
        val modelId: String,
    ) {
        /** The chosen route, or the first one when the chosen has no key. */
        val keyless: Boolean get() = apiKey.isBlank() || baseUrl.isBlank() || modelId.isBlank()
    }

    init {
        require(routes.isNotEmpty()) { "A provider chain needs at least one provider." }
    }

    private val ordered: List<Route> = routes.filter { !it.keyless }.ifEmpty { routes }

    private val engines: Map<Route, Llm> by lazy { ordered.associateWith(engineFor) }

    /** Which provider answered the most recent step, named for a human. */
    @Volatile
    var answeredBy: String? = null
        private set

    /**
     * Called when a later provider answers, with its name and why the earlier
     * ones did not. The episode log and the header use it, so a detour is
     * visible instead of looking like the chosen provider answered.
     */
    @Volatile
    var onFailover: ((answeredBy: String, reason: String) -> Unit)? = null

    /** Why the last step had to move on, or null when the first provider answered. */
    @Volatile
    var lastFailure: String? = null
        private set

    override val label: String
        get() = answeredBy?.let { "$it (cloud)" } ?: "${ordered.first().label} (cloud)"

    /** The routes in the order they will be tried, for the header and the tests. */
    fun routeLabels(): List<String> = ordered.map { it.label }

    /**
     * The routes in the order worth trying NOW. A provider that just refused
     * its key, ran out of credit or timed out is moved behind the healthy
     * ones; the old code recorded that health and then walked the same fixed
     * list on every step, so a dead provider was retried first forever.
     */
    internal fun routesForThisStep(): List<Route> =
        ordered.sortedBy {
            when {
                // Cooling (429/5xx/no credit/bad model/transport) and a key the
                // provider has refused both go behind providers that may work.
                router.cooling(it.providerId) -> 2
                router.state(it.providerId).health == ProviderRouter.Health.BROKEN_KEY -> 1
                else -> 0
            }
        }

    override suspend fun step(messages: List<Llm.Message>, tools: List<Llm.ToolSpec>): Llm.LlmResponse {
        // A-183: with no keyed route the old chain walked the keyless routes
        // and reported their 401s, blaming providers for a missing key.
        if (ordered.isEmpty()) {
            throw host.vorv.llm.NonRetryableLlmException(
                "No provider route has a key. Paste one in Setup before sending.",
            )
        }
        val failures = ArrayList<String>()
        var lastCode: Int? = null

        for (route in routesForThisStep()) {
            try {
                val response = engines.getValue(route).step(messages, tools)
                router.record(route.providerId, 200)
                answeredBy = route.label
                lastFailure = if (failures.isEmpty()) null else failures.joinToString("; ")
                if (failures.isNotEmpty()) {
                    val reason = failures.joinToString("; ")
                    host.vorv.tools.Attempt.of("tell the owner which provider answered") {
                        onFailover?.invoke(route.label, reason)
                    }
                }
                return response
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: LlmHttpException) {
                router.record(route.providerId, e.code, e.message ?: "")
                lastCode = e.code
                if (!worthAnotherProvider(e)) {
                    lastFailure = "${route.label}: ${e.message}"
                    throw e
                }
                failures += "${route.label}: ${reasonFor(e)}"
            } catch (e: Exception) {
                router.record(route.providerId, null, e.message ?: "")
                lastCode = null
                failures += "${route.label}: ${e.message ?: e.javaClass.simpleName}"
            }
        }

        val detail = failures.joinToString("; ")
        lastFailure = detail
        answeredBy = null
        throw RuntimeException(
            "No provider could answer just now${
                lastCode?.let { " (last status HTTP $it)" } ?: ""
            }: $detail. " +
                "That is the providers being unreachable, busy or out of credit — not your workspace. " +
                "Every provider and its reason is named above.",
        )
    }

    /**
     * Whether the same request sent to a different company is a genuine second
     * chance. A wrong key at provider A says nothing about provider B; a
     * malformed request is wrong everywhere, so it is not retried.
     */
    private fun worthAnotherProvider(e: LlmHttpException): Boolean = when {
        e.code == 401 || e.code == 403 -> true // this key, not this request
        e.code == 402 -> true // no credit here; another provider may serve it
        e.code == 404 -> true // this provider has no such model id
        e.unknownModel -> true // 400 naming a model: another provider may have it
        e.overloaded -> true // 429 or 5xx
        else -> false
    }

    companion object {
        /**
         * The chosen provider first, then every other provider the owner holds
         * a key for. Only real keys are used — the chain cannot invent a
         * credential — and the order after the first is the ship list, which is
         * strongest-coder-first.
         */
        fun routes(
            chosen: Provider,
            chosenBaseUrl: String,
            chosenModelId: String,
            keyFor: (Provider) -> String,
            modelFor: (Provider) -> String = { it.suggestions.firstOrNull() ?: "" },
            others: List<Provider> = ProviderRegistry.presets,
        ): List<Route> {
            // #240: a removed model id was still sent first on every task, so
            // every run began with a guaranteed 404. Replace it with the
            // chosen provider's own default before the request is built.
            val firstModel = if (ProviderRegistry.isRemovedModelId(chosenModelId)) {
                chosen.defaultModel
            } else {
                chosenModelId
            }
            val first = Route(
                providerId = chosen.id,
                label = if (firstModel.isBlank()) chosen.label else "${chosen.label} · $firstModel",
                baseUrl = chosenBaseUrl,
                apiKey = keyFor(chosen),
                modelId = firstModel,
            )
            val rest = others
                .filter { it.id != chosen.id }
                .mapNotNull { p ->
                    val key = keyFor(p)
                    // A removed id is never a fallback target either; use the
                    // provider's own suggestion instead of a hard-coded dead one.
                    val offered = modelFor(p)
                    val model = if (ProviderRegistry.isRemovedModelId(offered)) {
                        p.suggestions.firstOrNull { !ProviderRegistry.isRemovedModelId(it) }.orEmpty()
                    } else {
                        offered
                    }
                    if (key.isBlank() || model.isBlank() || p.baseUrl.isBlank()) return@mapNotNull null
                    Route(
                        providerId = p.id,
                        label = "${p.label} · $model",
                        baseUrl = p.baseUrl,
                        apiKey = key,
                        modelId = model,
                    )
                }
            return listOf(first) + rest
        }
    }

    private fun reasonFor(e: LlmHttpException): String = when {
        e.code == 401 || e.code == 403 -> "refused the key (HTTP ${e.code})"
        e.code == 402 -> "no credit for this model (HTTP 402)"
        e.code == 404 || e.unknownModel -> "does not serve that model id (HTTP ${e.code})"
        else -> "failed (HTTP ${e.code})"
    }
}
