package host.vorv.llm.provider

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * The pool: every free door Vorv can use, and the order to try them in.
 *
 * The owner said Vorv was built as a pool of providers and must never stop
 * because one free door closed. So the order lives here, once, as a list of
 * ids. Nothing else in the app decides it. To change the order, change
 * [order]; to add a door, add a [Provider] preset and its id here.
 *
 * Two rules this file exists to keep:
 *  - a door with no key is skipped, never called and failed;
 *  - each door rests for its own time after a refusal, so a used-up daily
 *    quota is not hammered on every request.
 */
object ProviderPool {

    /**
     * Best quality first, all free, none needing a card. SambaNova and
     * Cloudflare are not here: the owner reported on 2026-12-26 that getting a
     * key from either was too difficult. Pollinations (no key, in
     * [ProviderRegistry.keylessDoors]) replaced one of them. Cohere was tried
     * the same day and removed again: its key is a free trial, and the owner's
     * rule is that a free trial is not free. Anything after this list (his own
     * address) goes last, and his own address goes first when he picked it.
     */
    val order: List<String> = listOf(
        "nvidia",
        "groq",
        "gemini",
        "openrouter",
        "lightning",
        "huggingface",
    )

    /** Rest after "too many requests" for a door with no preset of its own. */
    const val DEFAULT_RATE_REST_MINUTES = 1L

    /** Rest after a used-up daily quota for a door with no preset of its own. */
    const val DEFAULT_DAILY_REST_MINUTES = 6 * 60L

    /**
     * How many other models one door may be asked to try after its first one
     * is refused. Enough to find a live coder, small enough that one bad door
     * cannot spend a whole step on itself (the chain tries each in turn).
     */
    const val MAX_ALTERNATES = 3

    /** The doors in try order. Every preset appears once; unknown ids are ignored. */
    fun providers(): List<Provider> = order.mapNotNull { ProviderRegistry.byId(it) }

    /**
     * Whether a door's address can be used as it stands. An address still
     * holding a placeholder until the owner pastes his own value is not tried —
     * it would only be a 404 at his expense.
     */
    fun addressUsable(provider: Provider): Boolean =
        provider.baseUrl.isNotBlank() && !provider.baseUrl.contains("{account_id}")

    /** The rest, in minutes, this door gets after [daily] (or a short rate limit). */
    fun restMinutes(providerId: String, daily: Boolean): Long =
        ProviderRegistry.byId(providerId)?.let {
            if (daily) it.dailyRestMinutes else it.rateRestMinutes
        } ?: if (daily) DEFAULT_DAILY_REST_MINUTES else DEFAULT_RATE_REST_MINUTES

    /**
     * The routes for one step, in the order worth trying.
     *
     * The chosen provider's saved address and model are used for the chosen
     * provider itself; every other door uses its own address, its own model
     * and its own key. A door with no key, no model, a blank address or an
     * unfilled placeholder is left out — never sent a request that can only
     * fail.
     */
    fun routes(
        chosen: Provider,
        chosenBaseUrl: String,
        chosenModelId: String,
        keyFor: (Provider) -> String,
        modelFor: (Provider) -> String = { it.defaultModel.ifBlank { it.suggestions.firstOrNull() ?: "" } },
        others: List<Provider> = ProviderRegistry.presets,
        /**
         * The models this door is really known to serve, from a cached
         * `GET /models` (null when nothing is cached yet). Used to widen the
         * candidate set beyond the curated ids, so the best-ranked model among
         * the ones the door actually lists is the one tried. Known-paid ids are
         * still dropped, so this can never introduce a paid model.
         */
        catalogFor: (String) -> List<ModelCatalog.Entry>? = { null },
        /** True when the router has put this model at this door to rest. */
        modelResting: (String, String) -> Boolean = { _, _ -> false },
    ): List<ProviderChainLlm.Route> {
        /**
         * The chosen door keeps its own place in the pool order. A door the
         * pool does not list — the owner's own address — goes first, because
         * he set it up himself and it costs nothing to reach.
         */
        val ordered: List<Provider> = (if (chosen.id in order) {
            val at = others.indexOfFirst { it.id == chosen.id }
            if (at >= 0) others.toMutableList().also { it[at] = chosen } else listOf(chosen) + others
        } else {
            listOf(chosen) + others
        }).distinctBy { it.id }

        return ordered.mapNotNull { p ->
            val saved = p.id == chosen.id
            // A saved address that belongs to another door is not this door's
            // address (see [BrainTarget.baseFor]); the preset wins, so one
            // door's model is never sent to a different company's host.
            val base = (if (saved) BrainTarget.baseFor(chosenBaseUrl, p.id) else "")
                .ifBlank { p.baseUrl }.trim().trimEnd('/')
            var model = (if (saved) chosenModelId else "").ifBlank {
                if (p.id == chosen.id) modelFor(chosen) else modelFor(p)
            }.trim()
            if (ProviderRegistry.isRemovedModelId(model)) {
                // #240: a removed id is never sent. The chosen door falls back
                // to its own default; another door to its own first suggestion.
                model = if (p.id == chosen.id) {
                    p.defaultModel.trim()
                } else {
                    p.suggestions.firstOrNull { !ProviderRegistry.isRemovedModelId(it) }.orEmpty()
                }
            }
            // The models this door can really serve for free: the curated ids
            // it ships, plus the ids its own live list contains when one is
            // known. A listed model whose price is known and not zero is
            // dropped — free and "price unknown" pass, "known-paid" does not.
            val curated = (listOf(p.defaultModel) + p.suggestions)
                .map { it.trim() }
                .filter { it.isNotBlank() && !ProviderRegistry.isRemovedModelId(it) }
            val live = catalogFor(p.id).orEmpty()
                .asSequence()
                .filter { it.id.isNotBlank() && !ProviderRegistry.isRemovedModelId(it.id) }
                .filter { it.free || !it.priceKnown }
                .map { it.id.trim() }
                .toList()
            // The saved model is always a candidate too, so an id the owner
            // typed himself (his custom address) is never dropped for being
            // absent from a list.
            val candidatePool = (curated + live + listOf(model))
                .filter { FreeModels.isFree(p.id, it) }
                .filter { !modelResting(p.id, it) }
                .distinct()
            // Best coder first among the ids this door can still serve. A saved
            // model that is free, listed and not resting is kept; otherwise the
            // best-ranked working model takes its place. No working free model
            // at all means the door is left out.
            val universe = candidatePool.sortedBy { CodingRanking.rankOf(it) }
            if (model !in universe) model = universe.firstOrNull().orEmpty()
            if (model.isBlank()) return@mapNotNull null
            val key = keyFor(p).trim()
            if ((p.needsKey && key.isBlank()) || base.isBlank()) return@mapNotNull null
            // An address placeholder is not an address yet.
            if (base.contains("{account_id}")) return@mapNotNull null
            // Order 8: if this model is degraded at this door, the same key
            // may still serve another of the door's own working models. The
            // cap keeps one bad door from spending the whole step on itself.
            val alternates = universe
                .filter { it != model }
                .take(MAX_ALTERNATES)
                .toList()
            // 0.9.90: the window each candidate model really has. The
            // provider's own model list says it (`context_length`), and the
            // vendor's documented window covers the models Vorv ships with.
            // The chain needs it to know which door can hold a request another
            // door refused for being too long.
            val windowsByModel: Map<String, Int> = buildMap {
                (catalogFor(p.id).orEmpty()).forEach { entry ->
                    val known = entry.contextLength?.takeIf { it > 0 }?.toInt()
                    if (known != null && entry.id.isNotBlank()) put(entry.id.trim(), known)
                }
                (listOf(model) + alternates).forEach { id ->
                    val documented = ModelWindows.windowFor(id)
                    if (documented != null) putIfAbsent(id, documented)
                }
            }
            ProviderChainLlm.Route(
                providerId = p.id,
                label = "${p.label} · $model",
                baseUrl = base,
                apiKey = key,
                modelId = model,
                alternateModels = alternates,
                keyOptional = !p.needsKey,
                contextWindows = windowsByModel,
            )
        }
    }

    /**
     * The routes the app's own Setup, Brain health, header and send path all
     * use for the saved provider/address/model and the keys on this phone.
     *
     * `routes` skips every door with no key and puts the keyed NVIDIA door in
     * its pool position, so this is the true order the next request will try.
     * The saved model is normalized first: an old small NVIDIA default is
     * upgraded to the big free model, and a removed id becomes blank so the
     * provider's own default takes over.
     */
    fun routesFor(
        providerId: String,
        cloudBaseUrl: String,
        cloudCustomModel: String,
        keys: Map<String, String>,
        /**
         * Order 10: runtime callers append the real keyless Kilo door after
         * every keyed route. The default stays false so the historical
         * "no keyed door means no cloud route" contract used by existing tests
         * is unchanged.
         */
        includeKeyless: Boolean = false,
        /**
         * The model list cache, when the caller has one. A cached, valid
         * `GET /models` per door widens the free candidate models so the best
         * working one is chosen; null keeps the curated ids only.
         */
        catalog: ModelCatalog? = null,
        /**
         * The pool's health table. Its per-model rest is honored here, so a
         * model that was refused on an earlier turn is not put back first.
         */
        router: ProviderRouter? = null,
    ): List<ProviderChainLlm.Route> {
        val pid = if (ProviderRegistry.byId(providerId) == null) ProviderRegistry.DEFAULT_ID else providerId
        val chosen = ProviderRegistry.byIdOrCustom(pid, cloudBaseUrl)
        val saved = ProviderRegistry.normalizeSavedModel(pid, cloudCustomModel)
        val target = BrainTarget.resolveFor(cloudBaseUrl, saved, pid)
        val keyed = routes(
            chosen = chosen,
            chosenBaseUrl = target.baseUrl,
            chosenModelId = target.modelId,
            keyFor = { p -> keys[p.id]?.trim().orEmpty() },
            catalogFor = { id -> catalog?.cached(id)?.takeIf { it.error == null }?.entries },
            modelResting = { id, model -> router?.isModelResting(id, model) == true },
        )
        // The owner's rule: the best coding model every time. So the keyed
        // doors are upgraded to the strongest model each can serve and ordered
        // best-model-first. His own custom address is left exactly as he set
        // it up — he chose that model himself and we have no ranking for it.
        val prioritized = if (pid == "custom") keyed else CodingRanking.prioritize(keyed)
        if (!includeKeyless) return prioritized
        // Runtime callers append every real keyless door after the keyed ones.
        // A keyless door already built as a keyed route is not added twice.
        val keyless = ProviderRegistry.keylessDoors
            .filter { p -> keyed.none { it.providerId == p.id } }
            .map { p ->
                val model = p.defaultModel.ifBlank { p.suggestions.firstOrNull().orEmpty() }
                val alternates = p.suggestions.filter { it.isNotBlank() && it != model }
                ProviderChainLlm.Route(
                    providerId = p.id,
                    label = "${p.label} · $model",
                    baseUrl = p.baseUrl,
                    apiKey = "",
                    modelId = model,
                    alternateModels = alternates,
                    keyOptional = true,
                    contextWindows = buildMap {
                        putAll(
                            catalog?.cached(p.id)?.takeIf { it.error == null }?.entries.orEmpty()
                                .mapNotNull { e ->
                                    val known = e.contextLength?.takeIf { it > 0 }?.toInt()
                                    if (known != null && e.id.isNotBlank()) e.id.trim() to known else null
                                },
                        )
                        (listOf(model) + alternates).forEach { id ->
                            ModelWindows.windowFor(id)?.let { putIfAbsent(id, it) }
                        }
                    },
                )
            }
        return prioritized + keyless
    }

    // ------------------------------------------------------------ the status line

    /** One door as Setup shows it. */
    data class Door(
        val label: String,
        /** It has a saved key, so Vorv can use it. */
        val hasKey: Boolean,
        /** It refused its key, so it stays out of the way until a new one is saved. */
        val keyRefused: Boolean = false,
        /** When its rest ends; null when it is not resting. */
        val restingUntil: Long? = null,
    )

    /**
     * The line Setup shows, in the owner's words and nothing else.
     *
     * No jargon: no "429", no "cooldown", no "provider". Which door is in use,
     * which are resting and until when, which needs a new key, and how many
     * times Vorv had to move to another door today.
     */
    fun statusText(
        current: String?,
        doors: List<Door>,
        switchesToday: Int,
        now: Long,
        zone: TimeZone = TimeZone.getDefault(),
    ): String {
        val usable = doors.filter { it.hasKey }
        if (usable.isEmpty()) {
            return "No door has a key yet. Paste one below, and Vorv uses whichever door answers."
        }
        val parts = ArrayList<String>()
        parts += current?.takeIf { it.isNotBlank() }?.let { "Using $it now." } ?: "Ready to use ${usable.first().label}."
        // A refused key has its own line below; its 100-year sentinel is not a
        // rest with an end time the owner should read.
        val resting = usable.filter { !it.keyRefused && (it.restingUntil ?: 0L) > now }
        if (resting.isNotEmpty()) {
            val named = resting.take(4).joinToString("; ") { "${it.label} until ${whenText(it.restingUntil!!, now, zone)}" }
            val more = if (resting.size > 4) " and ${resting.size - 4} more" else ""
            parts += "Resting: $named$more."
        }
        val refused = usable.filter { it.keyRefused }
        if (refused.isNotEmpty()) {
            parts += "Needs a new key: ${refused.joinToString(", ") { it.label }}."
        }
        parts += when (switchesToday) {
            0 -> "Vorv has not had to move to another door today."
            1 -> "Vorv moved to another door 1 time today."
            else -> "Vorv moved to another door $switchesToday times today."
        }
        return parts.joinToString(" ")
    }

    /** "14:32", "09:00 tomorrow", or "12 Dec 09:00" when it is further off. */
    internal fun whenText(until: Long, now: Long, zone: TimeZone = TimeZone.getDefault()): String {
        val time = SimpleDateFormat("HH:mm", Locale.US).apply { timeZone = zone }
        val day = SimpleDateFormat("yyyyMMdd", Locale.US).apply { timeZone = zone }
        val at = Date(until)
        val today = day.format(Date(now))
        return when (day.format(at)) {
            today -> time.format(at)
            day.format(Date(now + 24 * 60 * 60_000L)) -> "${time.format(at)} tomorrow"
            else -> SimpleDateFormat("d MMM HH:mm", Locale.US).apply { timeZone = zone }.format(at)
        }
    }
}
