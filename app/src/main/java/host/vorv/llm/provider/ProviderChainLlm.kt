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
 *  - A request the provider says is malformed (400/422 that names the
 *    messages/role/schema, not the model or a quota) is rethrown: every
 *    provider would say the same, and hopping would turn the owner's bug into
 *    silence. A provider-side refusal (Order 8: NVIDIA's 400 "DEGRADED
 *    function cannot be invoked", a 410 retired model) moves on by itself.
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
        CloudLlm(
            apiKey = route.apiKey,
            baseUrl = route.baseUrl,
            modelName = route.modelId,
            provider = ProviderRegistry.byId(route.providerId),
            // 0.9.90: the route's own window, so the engine's budget is the
            // model's window rather than a flat guess.
            contextWindow = route.windowOf(route.modelId),
        )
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
        /** Other model ids the same door may serve if this one cannot run. */
        val alternateModels: List<String> = emptyList(),
        /** True only for a real door that needs no key, such as Kilo's free door. */
        val keyOptional: Boolean = false,
        /**
         * The context window each model of this route really has, in tokens.
         *
         * The number comes from the provider's OWN model list when it
         * publishes one (`context_length` in `GET /models`), and from the
         * vendor's documented window for the models Vorv ships with. It is
         * carried here because the chain has to make a decision the engine
         * cannot: when a provider refuses a request for being too long for
         * its model, the chain must know whether another model at another door
         * has a WIDER window, or whether the request has to shrink.
         *
         * A model that is not in the map has an unknown window — which is
         * not the same as a small one, and is never guessed here.
         */
        val contextWindows: Map<String, Int> = emptyMap(),
    ) {
        val keyless: Boolean get() =
            baseUrl.isBlank() || modelId.isBlank() || (!keyOptional && apiKey.isBlank())

        /** The window of one model of this route, or null when it is unknown. */
        fun windowOf(model: String): Int? =
            contextWindows[model] ?: ModelWindows.windowFor(model)
    }

    init {
        require(routes.isNotEmpty()) { "A provider chain needs at least one provider." }
    }

    /**
     * Only doors this phone can actually use. A4-183: the old chain fell back
     * to the KEYLESS routes when none had a key, so it sent requests that could
     * only end in 401 and then blamed the providers for it.
     */
    /** Every route handed in, kept so the no-key sentence can name each door. */
    private val offered: List<Route> = routes

    private val ordered: List<Route> = routes.filter { !it.keyless }

    private val engines = java.util.concurrent.ConcurrentHashMap<Route, Llm>()

    private fun engine(route: Route): Llm = engines.computeIfAbsent(route) { engineFor(it) }

    /** Same door, another of its own models, tried only when the model itself is refused. */
    private fun alternateRoutes(route: Route): List<Route> =
        route.alternateModels
            .filter { it.isNotBlank() && it != route.modelId }
            .distinct()
            .map { alt ->
                val prefix = route.label.removeSuffix(route.modelId)
                route.copy(label = prefix + alt, modelId = alt, alternateModels = emptyList())
            }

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

    /** The doors worth asking NOW: the pool order minus the ones that refused
     * their key and the ones that are resting. This is read on every step,
     * because a door can close halfway through a task.
     *
     * 0.9.91: a door that refused its key is skipped while it is RESTING, not
     * forever. The router now gives that door a bounded re-probe interval, so
     * a key that was fixed on the provider's side (or a 403 from a gateway
     * that was briefly unhappy) comes back on its own. Saving a new key
     * still clears it at once.
     */
    internal fun routesForThisStep(): List<Route> =
        ordered.filter { !router.isResting(it.providerId) }
            .mapNotNull { liveRoute(it) }

    /**
     * The window this chain can really use: the WIDEST window among the doors
     * it may ask. The request is one request, so it is sized for the biggest
     * door available — and a door with a smaller window is skipped rather
     * than asked to hold something it cannot hold.
     */
    override val contextTokenBudget: Int
        get() {
            val windows = ordered.flatMap { route ->
                (listOf(route.modelId) + route.alternateModels).mapNotNull { route.windowOf(it) }
            }
            // 0.9.91: when NO door has a known window, the old flat 100 000
            // was a guess that was wrong for most models — a request sized for
            // 100k tokens is refused by a 32k model and the task dies at
            // iteration 1. The conservative documented fallback is used
            // instead: the request fits what the app actually knows.
            return windows.maxOrNull() ?: ModelWindows.UNKNOWN_MODEL_WINDOW
        }

    /**
     * A route with any model the router has put to rest removed. A bad model
     * (a retired id, a "degraded function") rests only that model, so the same
     * working door must still answer on another of its models; when every
     * model at the door is resting, the door is left out for this step.
     */
    private fun liveRoute(route: Route): Route? {
        val all = (listOf(route.modelId) + route.alternateModels)
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()
        val models = all.filter { !router.isModelResting(route.providerId, it) }
        if (models.isEmpty()) return null
        if (models == all) return route
        val prefix = route.label.removeSuffix(route.modelId)
        return route.copy(
            modelId = models.first(),
            label = prefix + models.first(),
            alternateModels = models.drop(1),
        )
    }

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
            val named = offered.joinToString("; ") { "${it.label}: no key saved" }
            throw host.vorv.llm.NonRetryableLlmException(
                "No door in the pool has a key. Doors with no key: $named. Paste one in Setup before sending.",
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
        // 0.9.90: the widest window a provider has REFUSED so far. A door
        // that says "my model holds 262144 tokens and you sent 300000" is not
        // broken — its model is simply too small for this request. The chain
        // must then ask a door whose window is BIGGER, and must not put the
        // small door to rest: it will answer the next, smaller request.
        var refusedWindow: Int? = null
        // The refusal itself, kept so the chain can hand the kernel the
        // provider's OWN number (the window it accepts) instead of a generic
        // "no provider could answer". The kernel shrinks the request to that
        // window and asks again.
        var contextRefusal: host.vorv.llm.ContextWindowExceededException? = null
        // True when a door failed for a reason OTHER than the request being
        // too long. Then the chain's own "no provider could answer" sentence
        // is the right one, because the request is not the only problem.
        var otherFailure = false
        // 0.9.91: how many doors answered HTTP 200 with a reply we cannot
        // use (not JSON, no choices, no assistant message). Such a door is
        // ALIVE — the address works and the key works — so another door may
        // still answer, and if none does the real cause must survive instead
        // of a generic "no provider could answer".
        var malformedFailures = 0
        var malformedCause: Throwable? = null
        // 0.9.91: a failure that can pass (a timeout, a transport error, a
        // 429, a 5xx). When every door failed for a reason that can pass, the
        // whole step is worth retrying; when they all failed for a reason
        // that cannot pass, an identical retry is pointless.
        var sawTransient = false
        // Order 10: when a real keyless fallback is in the pool, a degraded
        // chosen model must reach that other door before this chain silently
        // settles for another model on the same provider. Keyed-only chains
        // keep Order 8's same-door-first order exactly.
        val keylessFallback = available.any { it.keyOptional }
        val passes: List<Pair<Route, List<Route>>> = if (keylessFallback) {
            available.map { route -> route to listOf(route) } +
                available.map { route -> route to alternateRoutes(route) }
        } else {
            available.map { route -> route to (listOf(route) + alternateRoutes(route)) }
        }
        val alternatesAllowed = HashMap<Route, Boolean>()

        for ((route, attempts) in passes) {
            if (attempts.isEmpty()) continue
            // A bad key, a quota or an outage moves straight to the next door;
            // it must not spend a second call on another model at the same door.
            if (alternatesAllowed[route] == false) continue
            for ((index, attemptRoute) in attempts.withIndex()) {
                val primaryModel = index == 0
                // 0.9.90: a door whose model is known to hold LESS than a
                // window another door has already refused cannot hold this
                // request either. It is skipped rather than asked, so the
                // task spends its calls on doors that can actually answer.
                val knownWindow = attemptRoute.windowOf(attemptRoute.modelId)
                if (refusedWindow != null && knownWindow != null && knownWindow <= refusedWindow!!) {
                    failures += "${attemptRoute.label}: its window is $knownWindow tokens, " +
                        "which cannot hold a request another model refused"
                    continue
                }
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
                        val engine = engine(attemptRoute)
                        if (onDelta == null) engine.step(messages, tools)
                        else engine.stepStreaming(messages, tools, forward)
                    }
                    if (response == null) {
                        router.record(route.providerId, null, "no answer within ${perRouteBudgetMs / 1000}s", timedOut = true)
                        otherFailure = true
                        sawTransient = true
                        failures += "${attemptRoute.label}: did not answer in time"
                        if (emittedThisRoute) {
                            lastFailure = failures.joinToString("; ")
                            throw RuntimeException("${attemptRoute.label}: stream interrupted after partial text")
                        }
                        // A timeout is a detour: try the next model at this
                        // door, then the next door.
                        continue
                    }
                    router.record(route.providerId, 200)
                    // This model answered, so any earlier rest on it is over.
                    router.recordModel(route.providerId, attemptRoute.modelId, 200)
                    answeredBy = attemptRoute.label
                    lastFailure = if (failures.isEmpty()) null else failures.joinToString("; ")
                    if (failures.isNotEmpty()) {
                        router.noteSwitch()
                        val reason = failures.joinToString("; ")
                        host.vorv.tools.Attempt.of("tell the owner which provider answered") {
                            onFailover?.invoke(attemptRoute.label, reason)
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
                    otherFailure = true
                    sawTransient = true
                    failures += "${attemptRoute.label}: did not answer in time"
                    if (emittedThisRoute) {
                        lastFailure = failures.joinToString("; ")
                        throw RuntimeException("${attemptRoute.label}: stream interrupted after partial text")
                    }
                    continue
                } catch (e: host.vorv.llm.NonRetryableLlmException) {
                    // The door answered HTTP 200 and sent a reply we cannot use
                    // (malformed JSON, cut-off stream). The address is alive:
                    // do not put it to rest and do not wrap away the real
                    // error. But the door is also not the last word — another
                    // door may answer this same request, so the chain moves on
                    // and keeps the cause for the case where none does.
                    router.record(route.providerId, 200)
                    malformedFailures++
                    malformedCause = e
                    lastFailure = "${attemptRoute.label}: ${e.message}"
                    otherFailure = true
                    failures += "${attemptRoute.label}: ${e.message}"
                    if (emittedThisRoute) {
                        throw e
                    }
                    continue
                } catch (e: host.vorv.llm.ModelReplyException) {
                    router.record(route.providerId, 200)
                    malformedFailures++
                    malformedCause = e
                    lastFailure = "${attemptRoute.label}: ${e.message}"
                    otherFailure = true
                    failures += "${attemptRoute.label}: ${e.message}"
                    if (emittedThisRoute) {
                        throw e
                    }
                    continue
                } catch (e: host.vorv.llm.ContextWindowExceededException) {
                    // 0.9.90: the door answered and the key worked — the
                    // REQUEST was larger than this model's window, and the
                    // provider said how large its window is. That is a fact
                    // about the MODEL, not about the door's health, so:
                    //  - the door is NOT put to rest (it will serve the next,
                    //    smaller request), and
                    //  - the chain asks a door whose window is bigger.
                    val limit = e.limit
                    refusedWindow = maxOf(refusedWindow ?: 0, limit.maxContextTokens)
                    contextRefusal = e
                    failures += "${attemptRoute.label}: the request does not fit this model's " +
                        "context window (it accepts ${limit.maxContextTokens} tokens" +
                        (limit.requestedTokens?.let { ", the request was $it" } ?: "") + ")"
                    lastFailure = failures.joinToString("; ")
                    if (emittedThisRoute) {
                        throw e
                    }
                    // Keep going: the next door may have a wider window.
                    continue
                } catch (e: LlmHttpException) {
                    // A refusal that is about THIS model (a retired id, a
                    // "degraded function", an id the key may not use) rests the
                    // model, not the whole door: the same door's other models
                    // must still be usable, and the door must not be taken out
                    // for hours because one id is wrong. Key, quota and outage
                    // refusals stay facts about the door.
                    if (modelMayDiffer(e)) {
                        router.recordModel(route.providerId, attemptRoute.modelId, e.code, e.message ?: "")
                    } else {
                        router.record(route.providerId, e.code, e.message ?: "", keyless = route.keyOptional)
                    }
                    lastCode = e.code
                    otherFailure = true
                    // 429 and 5xx are the provider's own weather: they pass.
                    if (e.code == 429 || e.code in 500..599 || e.code == 408 || e.code == 425) {
                        sawTransient = true
                    }
                    if (emittedThisRoute) {
                        lastFailure = "${attemptRoute.label}: ${e.message} (after partial text)"
                        throw e
                    }
                    if (!worthAnotherProvider(e)) {
                        lastFailure = "${attemptRoute.label}: ${e.message}"
                        throw e
                    }
                    failures += "${attemptRoute.label}: ${reasonFor(e, attemptRoute.keyOptional)}"
                    // Another model at this same door helps only when the door
                    // blamed the model/function itself, not the key or quota.
                    if (!modelMayDiffer(e)) {
                        alternatesAllowed[route] = false
                        break
                    }
                } catch (e: Exception) {
                    router.record(route.providerId, null, e.message ?: "")
                    otherFailure = true
                    sawTransient = true
                    failures += "${attemptRoute.label}: ${e.message ?: e.javaClass.simpleName}"
                    if (emittedThisRoute) {
                        lastFailure = failures.joinToString("; ")
                        throw e
                    }
                    continue
                }
            }
        }

        val detail = failures.joinToString("; ")
        lastFailure = detail
        answeredBy = null
        // 0.9.90: when EVERY door refused for the same reason — the request is
        // larger than the window the provider itself named — the honest thing
        // is to hand that refusal on, typed, so the kernel can shrink the
        // request to the provider's own number and ask again. A generic
        // "no provider could answer" would throw the only usable fact away.
        if (contextRefusal != null && !otherFailure) {
            throw contextRefusal!!
        }
        // The doors not asked because they are resting are named too: otherwise
        // the sentence reads as if Vorv ran out of providers instead of as if
        // it is waiting for a used-up one to be free again.
        val waiting = ordered.filter { router.isResting(it.providerId) || router.keyRefused(it.providerId) }
        val resting = if (waiting.isEmpty()) "" else " Resting: ${restingDetail(waiting)}."
        // 0.9.91: when EVERY door answered HTTP 200 with a reply Vorv could
        // not use, the real cause is the honest answer — a generic "no
        // provider could answer" would throw away the only thing that was
        // actually said by the provider. The cause is rethrown as itself.
        if (malformedFailures > 0 && malformedFailures == failures.size && malformedCause != null) {
            throw malformedCause!!
        }
        throw ProviderChainExhaustedException(
            "No provider could answer just now${
                lastCode?.let { " (last status HTTP $it)" } ?: ""
            }: $detail.$resting " +
                "Every door was asked once, and each one's reason is named above. The work so far " +
                "is kept in the Tasks list — send the same message again to carry on.",
            deterministic = !sawTransient,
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
        e.code == 410 -> true // this model is retired here
        e.unknownModel -> true // 400 naming a model: another provider may have it
        e.overloaded -> true // 429 or 5xx
        // Order 8: the provider's own service refused the model (NVIDIA's 400
        // "DEGRADED function cannot be invoked") — not a malformed request.
        e.providerFault -> true
        // A 400 that blames a quota or an allowance is a closed door, not a
        // bad request: the next door can still answer it.
        router.looksDaily(e.message ?: "") -> true
        else -> false
    }

    /** True when another model id at the SAME door could answer this refusal. */
    private fun modelMayDiffer(e: LlmHttpException): Boolean {
        if (e.code == 401 || e.code == 403 || e.code == 402 || e.code == 429) return false
        if (router.looksDaily(e.message ?: "")) return false
        return e.code == 404 || e.code == 410 || e.unknownModel ||
            ((e.code == 400 || e.code == 422) && e.providerFault)
    }

    companion object {
        /**
         * One door's share of a step: the engine's own request budget PLUS a
         * margin, never the same number.
         *
         * The old 45 s cut preempted CloudLlm's own 150 s deadline and the
         * kernel's 240 s wall. A real reasoning model (a 550B model writing a
         * whole Kotlin file in one 8,192-token reply) can take more than 45 s.
         * The chain cancelled a working reply, put the only keyed door (NVIDIA)
         * to rest for 60 s, and threw — which ended the task on iteration 1.
         *
         * The margin matters as much as the length: when the wrap and the
         * engine carry the SAME deadline, the wrap fires first, the engine's
         * own "it did not answer in time" never arrives, and the door is
         * rested for a reply that was still being written. The backstop must
         * therefore be strictly LATER than the engine deadline, so the engine
         * reports its own timeout and the chain can say why.
         */
        const val DEFAULT_PER_ROUTE_BUDGET_MS = CloudLlm.REQUEST_BUDGET_MS + 30_000L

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

        private fun reasonFor(e: LlmHttpException, keyless: Boolean = false): String = when {
            (e.code == 401 || e.code == 403) && keyless ->
                "refused anonymous free access (HTTP ${e.code})"
            e.code == 401 || e.code == 403 -> "refused the key (HTTP ${e.code})"
            e.code == 402 -> "no credit for this model (HTTP 402)"
            e.code == 404 || e.unknownModel -> "does not serve that model id (HTTP ${e.code})"
            e.code == 410 -> "no longer serves that model (HTTP 410)"
            e.code == 408 || e.code == 425 -> "did not answer in time (HTTP ${e.code})"
            e.code == 429 -> "said too many requests (HTTP 429)"
            (e.code == 400 || e.code == 422) && e.providerFault -> {
                val detail = e.plainDetail
                "could not run that model (HTTP ${e.code}" + (if (detail.isNotBlank()) ": $detail" else "") + ")"
            }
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
 *
 * [deterministic] says whether an identical retry could possibly work. A
 * refusal that can pass (a timeout, a 429, a 5xx, a dead address) is NOT
 * deterministic: the kernel must retry, because the next attempt really can
 * answer. A refusal that cannot pass (a bad key, no credit, a retired model)
 * is deterministic, and retrying it only burns time and quota.
 */
class ProviderChainExhaustedException(
    message: String,
    val deterministic: Boolean = true,
) : RuntimeException(message)
