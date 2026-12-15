package host.vorv.llm.provider

import host.vorv.llm.CloudLlm
import host.vorv.llm.Llm
import host.vorv.llm.LlmHttpException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.cancellation.CancellationException

/**
 * Gate 0: many free doors, one of them closed, the task still answers.
 *
 * This walks the pool in [ProviderPool.order], so a dead key, an outage, a
 * used-up daily quota or a door that never answers is a detour — not the end
 * of the owner's work. The messages are handed to each door unchanged: the
 * request that provider one refused is the same request provider four answers.
 *
 * What it refuses to hide:
 *  - A request the provider says is malformed (400/422 that is not about a
 *    model id or a quota) is rethrown: every provider would say the same, and
 *    hopping would turn the owner's bug into silence.
 *  - A door with no key is never called. It is skipped, not tried and failed.
 *  - A door that is resting is not knocked on. When every door is resting the
 *    error says so, with the time each one is free again.
 *  - Every failure is recorded in the router with its HTTP code and sentence,
 *    and [lastFailure] keeps the reason for the header and the episode log.
 *  - When a later provider answers, [answeredBy] names it, so the label the
 *    header shows is the provider that actually spoke, never the chosen one.
 */
class ProviderChainLlm(
    routes: List<Route>,
    internal val router: ProviderRouter = ProviderRouter(),
    /** How long one door may take before the next one is asked. */
    private val perRouteBudgetMs: Long = DEFAULT_PER_ROUTE_BUDGET_MS,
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
        val keyless: Boolean get() = apiKey.isBlank() || baseUrl.isBlank() || modelId.isBlank()
    }

    init {
        require(routes.isNotEmpty()) { "A provider chain needs at least one provider." }
    }

    /**
     * Only doors this phone can actually use. A4-183: the old chain fell back
     * to the KEYLESS routes when none had a key, so it sent requests that could
     * only end in 401 and then blamed the providers for it.
     */
    private val ordered: List<Route> = routes.filter { !it.keyless }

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
        get() = answeredBy?.let { "$it (cloud)" } ?: "${ordered.firstOrNull()?.label ?: "no provider"} (cloud)"

    /** The routes in the order they will be tried, for the header and the tests. */
    fun routeLabels(): List<String> = ordered.map { it.label }

    /**
     * The doors worth asking NOW: the pool order minus the ones that refused
     * their key and the ones that are resting. This is read on every step,
     * because a door can close halfway through a task.
     */
    internal fun routesForThisStep(): List<Route> =
        ordered.filter { !router.isResting(it.providerId) && !router.keyRefused(it.providerId) }

    override suspend fun step(messages: List<Llm.Message>, tools: List<Llm.ToolSpec>): Llm.LlmResponse =
        runStep(messages, tools, null)

    override suspend fun stepStreaming(
        messages: List<Llm.Message>,
        tools: List<Llm.ToolSpec>,
        onDelta: suspend (String) -> Unit,
    ): Llm.LlmResponse = runStep(messages, tools, onDelta)

    private suspend fun runStep(
        messages: List<Llm.Message>,
        tools: List<Llm.ToolSpec>,
        onDelta: (suspend (String) -> Unit)?,
    ): Llm.LlmResponse {
        if (ordered.isEmpty()) {
            throw host.vorv.llm.NonRetryableLlmException(
                "No door in the pool has a key. Paste one in Setup before sending.",
            )
        }
        val available = routesForThisStep()
        if (available.isEmpty()) {
            answeredBy = null
            lastFailure = restingDetail(ordered)
            throw AllProvidersRestingException(
                "Every free door is resting right now: ${restingDetail(ordered)}. " +
                    "Vorv will not knock on a used-up door again and again. Send this again after " +
                    "that time, or paste another key in Setup — the work so far is kept in the Tasks list.",
            )
        }

        val failures = ArrayList<String>()
        var lastCode: Int? = null

        for (route in available) {
            var emittedThisRoute = false
            val forward: suspend (String) -> Unit = { delta ->
                if (delta.isNotEmpty()) {
                    emittedThisRoute = true
                    onDelta?.invoke(delta)
                }
            }
            try {
                // One door may not eat the whole step: a door that does not
                // answer in time is a detour, not a dead task.
                val response = withTimeoutOrNull(perRouteBudgetMs) {
                    val engine = engines.getValue(route)
                    if (onDelta == null) engine.step(messages, tools)
                    else engine.stepStreaming(messages, tools, forward)
                }
                if (response == null) {
                    router.record(route.providerId, null, "no answer within ${perRouteBudgetMs / 1000}s", timedOut = true)
                    failures += "${route.label}: did not answer in time"
                    if (emittedThisRoute) {
                        lastFailure = failures.joinToString("; ")
                        throw RuntimeException("${route.label}: stream interrupted after partial text")
                    }
                    continue
                }
                router.record(route.providerId, 200)
                answeredBy = route.label
                lastFailure = if (failures.isEmpty()) null else failures.joinToString("; ")
                if (failures.isNotEmpty()) {
                    router.noteSwitch()
                    val reason = failures.joinToString("; ")
                    host.vorv.tools.Attempt.of("tell the owner which provider answered") {
                        onFailover?.invoke(route.label, reason)
                    }
                }
                return response
            } catch (e: CancellationException) {
                // The owner pressed STOP, or the kernel's own wall ended this
                // step: that is not a provider failure, so it is rethrown. An
                // engine's OWN deadline also arrives here as a cancellation;
                // when this coroutine is still active it was the engine's
                // timeout, and the next door is the right answer.
                currentCoroutineContext().ensureActive()
                router.record(route.providerId, null, e.message ?: "it did not answer in time", timedOut = true)
                failures += "${route.label}: did not answer in time"
                if (emittedThisRoute) {
                    lastFailure = failures.joinToString("; ")
                    throw RuntimeException("${route.label}: stream interrupted after partial text")
                }
            } catch (e: host.vorv.llm.NonRetryableLlmException) {
                // The door answered HTTP 200 and sent a reply we cannot use
                // (malformed JSON, cut-off stream). The address is alive: do
                // not put it to rest and do not wrap away the real error.
                router.record(route.providerId, 200)
                lastFailure = "${route.label}: ${e.message}"
                throw e
            } catch (e: host.vorv.llm.ModelReplyException) {
                router.record(route.providerId, 200)
                lastFailure = "${route.label}: ${e.message}"
                throw e
            } catch (e: LlmHttpException) {
                router.record(route.providerId, e.code, e.message ?: "")
                lastCode = e.code
                if (emittedThisRoute) {
                    lastFailure = "${route.label}: ${e.message} (after partial text)"
                    throw e
                }
                if (!worthAnotherProvider(e)) {
                    lastFailure = "${route.label}: ${e.message}"
                    throw e
                }
                failures += "${route.label}: ${reasonFor(e)}"
            } catch (e: Exception) {
                router.record(route.providerId, null, e.message ?: "")
                failures += "${route.label}: ${e.message ?: e.javaClass.simpleName}"
                if (emittedThisRoute) {
                    lastFailure = failures.joinToString("; ")
                    throw e
                }
            }
        }

        val detail = failures.joinToString("; ")
        lastFailure = detail
        answeredBy = null
        // The doors not asked because they are resting are named too: otherwise
        // the sentence reads as if Vorv ran out of providers instead of as if
        // it is waiting for a used-up one to be free again.
        val waiting = ordered.filter { router.isResting(it.providerId) || router.keyRefused(it.providerId) }
        val resting = if (waiting.isEmpty()) "" else " Resting: ${restingDetail(waiting)}."
        throw ProviderChainExhaustedException(
            "No provider could answer just now${
                lastCode?.let { " (last status HTTP $it)" } ?: ""
            }: $detail.$resting " +
                "Every door was asked once, and each one's reason is named above. The work so far " +
                "is kept in the Tasks list — send the same message again to carry on.",
        )
    }

    /** Each resting or refused door, in plain words, with the time it is free. */
    private fun restingDetail(routes: List<Route>): String =
        routes.joinToString("; ") { route ->
            when {
                router.keyRefused(route.providerId) -> "${route.label} needs a new key"
                router.restingUntil(route.providerId) != null ->
                    "${route.label} until ${ProviderPool.whenText(router.restingUntil(route.providerId)!!, router.now())}"
                else -> route.label
            }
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
        // A 400 that blames a quota or an allowance is a closed door, not a
        // bad request: the next door can still answer it.
        router.looksDaily(e.message ?: "") -> true
        else -> false
    }

    companion object {
        /**
         * One door's share of a step: as long as the engine's own request
         * budget, never shorter.
         *
         * The old 45 s cut preempted CloudLlm's own 150 s deadline and the
         * kernel's 240 s wall. A real reasoning model (a 550B model writing a
         * whole Kotlin file in one 8,192-token reply) can take more than 45 s.
         * The chain cancelled a working reply, put the only keyed door (NVIDIA)
         * to rest for 60 s, and threw — which ended the task on iteration 1.
         * The engine already owns its request deadline; this wrap is only the
         * backstop for an engine without one, so it must not cut first.
         */
        const val DEFAULT_PER_ROUTE_BUDGET_MS = CloudLlm.REQUEST_BUDGET_MS

        /**
         * The chosen provider's own address and model, then every other door
         * in the pool that has a key. Order and skipping live in
         * [ProviderPool.routes], so there is one place to change them.
         */
        fun routes(
            chosen: Provider,
            chosenBaseUrl: String,
            chosenModelId: String,
            keyFor: (Provider) -> String,
            modelFor: (Provider) -> String = { it.defaultModel.ifBlank { it.suggestions.firstOrNull() ?: "" } },
            others: List<Provider> = ProviderRegistry.presets,
        ): List<Route> = ProviderPool.routes(
            chosen = chosen,
            chosenBaseUrl = chosenBaseUrl,
            chosenModelId = chosenModelId,
            keyFor = keyFor,
            modelFor = modelFor,
            others = others,
        )

        private fun reasonFor(e: LlmHttpException): String = when {
            e.code == 401 || e.code == 403 -> "refused the key (HTTP ${e.code})"
            e.code == 402 -> "no credit for this model (HTTP 402)"
            e.code == 404 || e.unknownModel -> "does not serve that model id (HTTP ${e.code})"
            e.code == 429 -> "said too many requests (HTTP 429)"
            else -> "failed (HTTP ${e.code})"
        }
    }
}

/**
 * Every free door is shut by its own rest time, not by a fault. The sentence
 * says when each one is free, so the owner can wait or paste another key.
 */
class AllProvidersRestingException(message: String) : RuntimeException(message)

/**
 * Every keyed door was tried in this step and each failed for its own reason.
 * Typed so the kernel does not retry the whole pool three more times.
 */
class ProviderChainExhaustedException(message: String) : RuntimeException(message)
