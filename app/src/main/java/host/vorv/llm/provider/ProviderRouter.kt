package host.vorv.llm.provider

/**
 * Remembers which door answered, and for how long a closed one stays shut.
 *
 * This is a health table, not a scheduler. It never invents a provider and
 * never retries a request whose CONTENT was refused (400/422 that is not about
 * a quota or a model id).
 *
 * The owner's rule: a used-up daily door must not be hammered on every
 * request. So the rest is a property of the DOOR ([ProviderPool.restMinutes]):
 * NVIDIA allows 40 a minute, Groq 1,000 a day, and a daily quota that is gone
 * is gone until tomorrow. A door that refuses its key is out of the way until
 * the owner saves a new one.
 */
class ProviderRouter(
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val cooldownMs: Long = 60_000L,
) {
    enum class Health { UNKNOWN, OK, BUSY, NO_CREDIT, BROKEN_KEY, NOT_FOUND, DEAD_ADDRESS }

    data class State(
        val health: Health = Health.UNKNOWN,
        val code: Int? = null,
        val detail: String = "",
        val until: Long = 0L,
        val wins: Int = 0,
        val losses: Int = 0,
    ) {
        val cooling: Boolean get() = until > 0L
    }

    private val states = LinkedHashMap<String, State>()

    /** Today's moves from one door to the next, kept for the plain status line. */
    private var switchDay = -1L
    private var switchCount = 0

    fun state(id: String): State = states[id] ?: State()

    /** The time this router judges rests by (its own clock, not the wall). */
    fun now(): Long = clock()

    /** True while the router says this provider should not be tried. */
    fun cooling(id: String): Boolean = state(id).until > clock()

    /** Same question, in the words the chain uses. */
    fun isResting(id: String): Boolean = cooling(id)

    /** When its rest ends, or null when it is not resting. */
    fun restingUntil(id: String): Long? = state(id).until.takeIf { it > clock() }

    /** It refused the key it was given; only a new key clears this. */
    fun keyRefused(id: String): Boolean = state(id).health == Health.BROKEN_KEY

    // ---------------------------------------------------------- one model's health
    //
    // A door can be fine while ONE model at it is refused or retired (HTTP 404
    // "no such model", 410 "gone", 400 "degraded function", an id the key may
    // not use). The owner's rule is to move on and keep working, so that is a
    // fact about the MODEL, not the whole door: it must not take a working
    // door out for hours, and it must not be retried on the next step. This
    // table remembers the bad ids per door. A success on the same id clears it.

    private val modelStates = LinkedHashMap<String, State>()

    private fun modelKey(id: String, model: String): String = id + "\u0000" + model.trim()

    /** One model's health at one door. */
    fun modelState(id: String, model: String): State = modelStates[modelKey(id, model)] ?: State()

    /** True while this MODEL at this door should not be tried. */
    fun isModelResting(id: String, model: String): Boolean = modelState(id, model).until > clock()

    /** When this model's rest ends, or null when it is not resting. */
    fun modelRestingUntil(id: String, model: String): Long? =
        modelState(id, model).until.takeIf { it > clock() }

    /**
     * Records the outcome of a call that failed because of the MODEL, not the
     * key or the door's quota: 404/410 (bad or retired id), a 400/422 that
     * blames the model ("degraded function"), or a model that timed out. A
     * structural refusal rests the id for the door's daily time; a transient
     * one for its rate-limit time. A 200 clears it.
     */
    fun recordModel(
        id: String,
        model: String,
        code: Int?,
        errorText: String = "",
        timedOut: Boolean = false,
    ): State {
        val now = clock()
        val key = modelKey(id, model)
        val prev = modelStates[key] ?: State()
        val daily = looksDaily(errorText) || code == 404 || code == 410 || code == 402
        val next = when {
            code in 200..299 -> prev.copy(health = Health.OK, detail = "", until = 0L, wins = prev.wins + 1, code = code)
            code == null && timedOut -> prev.copy(
                health = Health.BUSY,
                detail = "it did not answer in time",
                until = now + restMs(id, daily = false),
                losses = prev.losses + 1,
                code = null,
            )
            code == null -> prev.copy(
                health = Health.BUSY,
                detail = errorText.ifBlank { "the model did not answer" },
                until = now + restMs(id, daily = false),
                losses = prev.losses + 1,
                code = null,
            )
            code == 404 || code == 410 -> prev.copy(
                health = Health.NOT_FOUND,
                detail = errorText.ifBlank { "this door does not serve that model" },
                until = now + restMs(id, daily = true),
                losses = prev.losses + 1,
                code = code,
            )
            code == 402 -> prev.copy(
                health = Health.NO_CREDIT,
                detail = "it is out of free credit for that model",
                until = now + restMs(id, daily = true),
                losses = prev.losses + 1,
                code = code,
            )
            code == 429 && daily -> prev.copy(
                health = Health.NO_CREDIT,
                detail = "that model used up its free allowance for today",
                until = now + restMs(id, daily = true),
                losses = prev.losses + 1,
                code = code,
            )
            code == 429 -> prev.copy(
                health = Health.BUSY,
                detail = "the door is rate-limiting this model",
                until = now + restMs(id, daily = false),
                losses = prev.losses + 1,
                code = code,
            )
            code in 400..499 -> prev.copy(
                health = Health.BUSY,
                detail = errorText.ifBlank { "that model could not run (HTTP $code)" },
                until = now + restMs(id, daily = true),
                losses = prev.losses + 1,
                code = code,
            )
            code in 500..599 -> prev.copy(
                health = Health.BUSY,
                detail = "the door is having an outage (HTTP $code)",
                until = now + restMs(id, daily = false),
                losses = prev.losses + 1,
                code = code,
            )
            else -> prev.copy(
                health = Health.BUSY,
                detail = errorText,
                until = now + restMs(id, daily = true),
                losses = prev.losses + 1,
                code = code,
            )
        }
        modelStates[key] = next
        return next
    }

    /** Forget one model's rest (e.g. the owner edited the id). */
    fun forgetModel(id: String, model: String) {
        modelStates.remove(modelKey(id, model))
    }

    /**
     * Records the outcome of one Setup probe. A passing probe is a real HTTP
     * 200, not a transport failure: recording `code = null` here used to put
     * the working door to rest for 60 seconds right after Setup said it works.
     */
    fun recordProbe(id: String, error: Throwable?) {
        if (error == null) {
            record(id, 200)
        } else {
            record(id, (error as? host.vorv.llm.LlmHttpException)?.code, error.message.orEmpty())
        }
    }

    /** A saved key is a new fact, so a refusal from the old one is forgotten. */
    fun forgetKeyRefusal(id: String) {
        if (keyRefused(id)) states.remove(id)
    }

    fun all(): Map<String, State> = states.toMap()

    /** How many times Vorv moved to another door today. */
    fun switchesToday(): Int {
        val day = clock() / DAY_MS
        return if (day == switchDay) switchCount else 0
    }

    /** One move, counted once per request that had to change doors. */
    fun noteSwitch() {
        val day = clock() / DAY_MS
        if (day != switchDay) {
            switchDay = day
            switchCount = 0
        }
        switchCount++
    }

    /**
     * Records the outcome of one real call. `code` is the HTTP status, or null
     * for a transport failure or a timeout. Returns the state after recording,
     * so callers can report the same truth they store.
     */
    fun record(
        id: String,
        code: Int?,
        errorText: String = "",
        timedOut: Boolean = false,
        /** A keyless door has no owner key to blame or replace. */
        keyless: Boolean = false,
    ): State {
        val now = clock()
        val prev = states[id] ?: State()
        val daily = looksDaily(errorText)
        val next = when {
            code == null && timedOut -> prev.copy(
                health = Health.BUSY,
                detail = "it did not answer in time",
                until = now + cooldownMs,
                losses = prev.losses + 1,
                code = null,
            )
            code == null -> prev.copy(
                health = Health.DEAD_ADDRESS,
                detail = errorText.ifBlank { "the address did not answer" },
                until = now + cooldownMs,
                losses = prev.losses + 1,
                code = null,
            )
            code in 200..299 -> prev.copy(health = Health.OK, detail = "", until = 0L, wins = prev.wins + 1, code = code)
            // A used-up daily allowance arrives as 429 or 402, and the body
            // says which. Those two need the long rest; a plain burst is a
            // short one.
            code == 429 && daily -> prev.copy(
                health = Health.NO_CREDIT,
                detail = "it used up its free allowance for today",
                until = now + restMs(id, daily = true),
                losses = prev.losses + 1,
                code = code,
            )
            code == 429 -> prev.copy(
                health = Health.BUSY,
                detail = "the provider is rate-limiting this key",
                until = now + restMs(id, daily = false),
                losses = prev.losses + 1,
                code = code,
            )
            code == 402 -> prev.copy(
                health = Health.NO_CREDIT,
                detail = "it is out of free credit for that model",
                until = now + restMs(id, daily = true),
                losses = prev.losses + 1,
                code = code,
            )
            code in 500..599 -> prev.copy(
                health = Health.BUSY,
                detail = "the provider is having an outage (HTTP $code)",
                until = now + cooldownMs,
                losses = prev.losses + 1,
                code = code,
            )
            code == 401 || code == 403 -> if (keyless) prev.copy(
                health = Health.NO_CREDIT,
                detail = "its anonymous free access was refused (HTTP $code)",
                // Free access can stop; rest it like a used-up daily allowance,
                // never tell the owner to paste a key for a keyless door.
                until = now + restMs(id, daily = true),
                losses = prev.losses + 1,
                code = code,
            ) else prev.copy(
                health = Health.BROKEN_KEY,
                detail = "this provider refused the key (HTTP $code)",
                // 0.9.91: the old rest was 100 YEARS, so one 401 — or one
                // 403 from a gateway that was briefly unhappy — took the door
                // out of the pool for the rest of the owner's life. The key
                // can be fixed on the provider's side (re-enabled, plan
                // changed, an IP allowlist widened), and the owner can always
                // clear it at once by saving a new key. So the door rests for
                // a bounded re-probe interval and is asked again after it.
                until = now + KEY_REPROBE_MS,
                losses = prev.losses + 1,
                code = code,
            )
            code == 404 -> prev.copy(
                health = Health.NOT_FOUND,
                detail = "no such model at this provider (HTTP 404)",
                until = now + restMs(id, daily = true),
                losses = prev.losses + 1,
                code = code,
            )
            // A 400 that blames the account's quota is a closed door too.
            code in 400..499 && daily -> prev.copy(
                health = Health.NO_CREDIT,
                detail = "it used up its free allowance for today",
                until = now + restMs(id, daily = true),
                losses = prev.losses + 1,
                code = code,
            )
            else -> prev.copy(
                health = Health.BUSY,
                detail = errorText.ifBlank { "HTTP $code" },
                until = 0L,
                losses = prev.losses + 1,
                code = code,
            )
        }
        states[id] = next
        return next
    }

    /** Whether a refusal's words say "today's allowance", not "slow down". */
    internal fun looksDaily(errorText: String): Boolean {
        val b = errorText.lowercase()
        return listOf(
            "per day", "a day", "/day", "daily", "today", "rpd", "quota",
            "out of credit", "insufficient", "balance", "billing", "allowance",
        ).any { b.contains(it) }
    }

    private fun restMs(id: String, daily: Boolean): Long =
        ProviderPool.restMinutes(id, daily) * 60_000L

    fun forget(id: String) {
        states.remove(id)
        val prefix = "$id\u0000"
        modelStates.keys.removeIf { it.startsWith(prefix) }
    }

    fun clear() {
        states.clear()
        modelStates.clear()
        switchDay = -1L
        switchCount = 0
    }

    /**
     * Providers in the order worth trying: the chosen one first, then others
     * the owner has a key for and which are not cooling, then cooling ones.
     * Only providers with a key are ever returned — the router cannot invent
     * a credential.
     */
    fun order(chosen: String, candidates: List<Provider>, hasKey: (Provider) -> Boolean): List<Provider> {
        val now = clock()
        val live = candidates.filter { hasKey(it) }
        val first = live.firstOrNull { it.id == chosen }?.let { listOf(it) } ?: emptyList()
        val rest = live.filter { it.id != chosen }
        val (ready, cooling) = rest.partition { !(states[it.id]?.until ?: 0L).let { u -> u > now } }
        return first + ready.filter { states[it.id]?.health != Health.BROKEN_KEY } +
            ready.filter { states[it.id]?.health == Health.BROKEN_KEY } + cooling
    }

    private companion object {
        const val DAY_MS = 24 * 60 * 60_000L
        /**
         * How long a door that refused its key stays out of the way before it
         * is asked once more.
         *
         * The [OI] error guide is explicit that a 401 means the credential
         * itself is wrong ("Ensure the correct API key and requesting
         * organization are being used"), but the SAME status also arrives
         * when the key belongs to another organization, when an IP allowlist
         * changed, or when a gateway in front of the provider refuses it for
         * a moment. A 100-year rest turned every one of those into a dead
         * door for good.
         */
        const val KEY_REPROBE_MS = 30L * 60_000L
    }
}
