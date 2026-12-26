package host.vorv.llm.provider

/**
 * A cloud provider, as data.
 *
 * One vendor's model list used to be compiled into the brain: one base URL, one enum of model ids,
 * one key slot. When that provider was over-subscribed the app had nothing —
 * which is exactly what the owner reported. Nothing here is an enum that gates
 * routing: a provider is an address, a way of presenting a key, and where its
 * model list lives. Presets below are suggestions; the owner's own entry is a
 * provider too.
 */
data class Provider(
    val id: String,
    val label: String,
    val baseUrl: String,
    /** Presets with a free tier are named as such so Setup can say it. */
    val freeTier: Boolean = false,
    /** Not used to route; shown in Setup and by the router as a tie-breaker. */
    val capability: Capability = Capability.GENERAL,
    /**
     * Relative path appended to [baseUrl] for the model list, or a full https
     * address when a vendor's model list lives on a different API path.
     */
    val modelsPath: String = "/models",
    /** Whether the provider is known to accept OpenAI-style tool schemas. */
    val supportsTools: Boolean = true,
    /**
     * The id this provider serves when the owner has not chosen one. A default,
     * not a catalogue: no other ids are compiled in.
     */
    val defaultModel: String = "",
    /** Suggested strong coder/reasoner ids; only suggestions, never trusted. */
    val suggestions: List<String> = emptyList(),
    val notes: String = "",
    /** How this provider wants the key presented. Sent only when it is not BEARER. */
    val authStyle: AuthStyle = AuthStyle.BEARER,
    /**
     * Whether this door needs a key from the owner. Kilo's anonymous free door
     * needs none; every keyed preset keeps the default so a blank key still
     * skips it.
     */
    val needsKey: Boolean = true,
    /**
     * Minutes this provider rests after it says "too many requests". Each
     * door has its own pace (NVIDIA allows 40 a minute, Groq 1,000 a day),
     * so the rest is a property of the door, not one number for all of them.
     */
    val rateRestMinutes: Long = 1L,
    /** Minutes it rests after a daily quota is used up. */
    val dailyRestMinutes: Long = 6 * 60L,
) {
    enum class Capability { CODE, REASONING, GENERAL }

    /** A provider that wants a different header is not a special case in code. */
    enum class AuthStyle(val header: String, val prefix: String) {
        BEARER("Authorization", "Bearer "),
        X_API_KEY("x-api-key", ""),
        API_KEY("api-key", ""),
        NONE("", ""),
    }

    val keyId: String get() = "key.$id"

    companion object {
        fun custom(baseUrl: String, label: String = "your provider") = Provider(
            id = "custom",
            label = label,
            baseUrl = baseUrl,
            capability = Capability.GENERAL,
            notes = "Any address that speaks /chat/completions",
        )
    }
}

/**
 * The routes the app ships with: free or bring-your-own, and only those.
 *
 * The owner does not pay for a model and does not want a wall of provider
 * buttons, so this list is deliberately short — NVIDIA, Groq, Google Gemini,
 * OpenRouter (free ids), Cohere (free trial key), Lightning, Hugging Face (a
 * router, honestly labelled as paid), and the owner's own address. Anything
 * else is added as Custom, not compiled in.
 *
 * SambaNova and Cloudflare Workers AI were removed on 2026-12-26: the owner
 * reported that getting an API key from either was too difficult. They were
 * replaced the same day by Cohere (one click with Google or GitHub; the trial
 * key is made with the account) and Pollinations (a no-key door), so the pool
 * did not shrink.
 */
object ProviderRegistry {

    /**
     * The route an install starts on, and where an unknown saved id lands.
     * Owner order (2026-12-15): NVIDIA's big free 550B model is the default.
     * The try ORDER is [ProviderPool.order], which is a different question.
     */
    const val DEFAULT_ID = "nvidia"

    /**
     * The big free NVIDIA model the owner asked for: 550B total, 55B active,
     * 1M context. The free NVIDIA endpoint serves it with the same key
     * (https://build.nvidia.com/nvidia/nemotron-3-ultra-550b-a55b/apireference).
     */
    const val NVIDIA_BIG_MODEL = "nvidia/nemotron-3-ultra-550b-a55b"

    /**
     * The smaller E4B model that older builds saved automatically when the
     * NVIDIA chip was picked. It is still a valid NVIDIA fallback, but it is
     * not what the owner wants as the default.
     */
    const val NVIDIA_LEGACY_SMALL_MODEL = "nvidia/nemotron-3.5-bolt-e4b"

    /**
     * Ids the owner does not want offered, whatever the provider's live list
     * says. GLM is a family (owner decision: "all of the GLM models need to be
     * removed"); the rest were named one by one in a screenshot of the model
     * picker and are pinned exactly, so a similarly named id is not caught by
     * accident.
     */
    private val removedFamilies = listOf("glm")

    private val removedIds = setOf(
        "openai/gpt-oss-20b",
        "openai/gpt-oss-safeguard-20b",
        "openai/gpt-oss-120b",
        "meta-llama/llama-prompt-guard-2-22m",
        "meta-llama/llama-prompt-guard-2-86m",
        "allam-2-7b",
        "canopylabs/orpheus-arabic-saudi",
    )

    /**
     * #104: the family check used a raw substring, so any future id merely
     * containing those three letters was hidden from the picker without a
     * line in [removedIds]. A family now has to be a whole id segment.
     */
    private fun inRemovedFamily(lower: String): Boolean = removedFamilies.any { family ->
        Regex("(^|[^a-z0-9])" + Regex.escape(family) + "([^a-z0-9]|$)").containsMatchIn(lower)
    }

    fun isRemovedModelId(id: String): Boolean {
        val lower = id.trim().lowercase()
        return lower in removedIds || inRemovedFamily(lower)
    }

    /** The count Setup reports as hidden, so the list never lies by omission. */
    fun hiddenModelCount(ids: List<String>): Int = ids.count { isRemovedModelId(it) }

    /**
     * The model a saved value really means. Removed ids become blank, and the
     * old small NVIDIA default is upgraded to the big free model so a saved
     * value from an older build cannot keep the app on the small model or on a
     * model the owner has no key for.
     */
    fun normalizeSavedModel(providerId: String, rawModel: String): String {
        val trimmed = rawModel.trim()
        val usable = if (isRemovedModelId(trimmed)) "" else trimmed
        return if (providerId == "nvidia" && usable == NVIDIA_LEGACY_SMALL_MODEL) {
            NVIDIA_BIG_MODEL
        } else {
            usable
        }
    }

    /**
     * Every free door Vorv ships with, in the order he asked for: best
     * quality first, all free, none needing a card. The addresses, models and
     * limits were read from each vendor's own pages (2026-12-11).
     *
     * Reordering is one line: [ProviderPool.order].
     */
    val presets: List<Provider> = listOf(
        Provider(
            id = "nvidia",
            label = "NVIDIA build",
            baseUrl = "https://integrate.api.nvidia.com/v1",
            freeTier = true,
            capability = Provider.Capability.CODE,
            defaultModel = NVIDIA_BIG_MODEL,
            suggestions = listOf(
                NVIDIA_BIG_MODEL,
                // Live on this key (tested 2026-12-20 through Setup → Test),
                // so a degraded big model falls to a working one on the same
                // turn instead of waiting on the legacy small model.
                "nvidia/nemotron-3.5-lightning-30b-a3b",
                NVIDIA_LEGACY_SMALL_MODEL,
                "nvidia/llama-3.3-nemotron-super-49b-v1",
            ),
            // Their own site: a free trial tier, no credit card, rate limited.
            notes = "Free to try, no card. Big models, about 40 requests a minute and no " +
                "published monthly cap.",
            rateRestMinutes = 1L,
            dailyRestMinutes = 6 * 60L,
        ),
        Provider(
            id = "groq",
            label = "Groq",
            baseUrl = "https://api.groq.com/openai/v1",
            freeTier = true,
            capability = Provider.Capability.CODE,
            defaultModel = "qwen/qwen3.8-27b",
            suggestions = listOf("qwen/qwen3.8-27b"),
            // Their rate-limit page: 30 a minute and 1,000 a day on the free plan.
            notes = "Free plan, no card: 30 requests a minute and 1,000 a day — the widest " +
                "free daily door here.",
            rateRestMinutes = 1L,
            dailyRestMinutes = 6 * 60L,
        ),
        Provider(
            id = "gemini",
            label = "Google Gemini",
            baseUrl = "https://generativelanguage.googleapis.com/v1beta/openai",
            freeTier = true,
            capability = Provider.Capability.GENERAL,
            defaultModel = "gemini-3.8-flash",
            suggestions = listOf("gemini-3.8-flash"),
            // Their pricing page: the Flash tier is free of charge; the daily
            // numbers are per project and shown in AI Studio.
            notes = "Free tier, no card. The daily numbers are per project and shown in " +
                "AI Studio; free-tier prompts may be used to improve their products.",
            rateRestMinutes = 1L,
            dailyRestMinutes = 6 * 60L,
        ),
        Provider(
            id = "openrouter",
            label = "OpenRouter",
            baseUrl = "https://openrouter.ai/api/v1",
            freeTier = true,
            capability = Provider.Capability.CODE,
            modelsPath = "/models",
            // The owner does not pay for a model, so the default and the
            // suggestions are free ids only. `openrouter/free` is OpenRouter's
            // own alias that routes to whichever free model is up.
            defaultModel = "openrouter/free",
            suggestions = listOf(
                "openrouter/free",
                "google/gemma-4-31b-it:free",
                "nvidia/nemotron-3-ultra-550b-a55b:free",
            ),
            notes = "One key, many vendors. Model ids are vendor/model. Free models are capped at " +
                "20 requests a minute and 50 a day until $10 of credit has been bought once, so a long " +
                "run will hit the cap.",
            rateRestMinutes = 1L,
            dailyRestMinutes = 6 * 60L,
        ),
        Provider(
            id = "cohere",
            label = "Cohere",
            // Their OpenAI-compatible guide names this base for the OpenAI SDK
            // (docs.cohere.com/docs/compatibility-api, checked 2026-12-26).
            baseUrl = "https://api.cohere.ai/compatibility/v1",
            freeTier = true,
            capability = Provider.Capability.CODE,
            // The compatibility API has no model list; their v1 API does:
            // GET https://api.cohere.ai/v1/models returns {"models":[{"name":…}]}.
            modelsPath = "https://api.cohere.ai/v1/models",
            defaultModel = "command-a-plus-05-2026",
            suggestions = listOf(
                "command-a-plus-05-2026",
                "north-mini-code-1.0",
                "command-a-03-2025",
            ),
            // Their pricing FAQ: a trial key is created with the account and is
            // free; the rate-limit page: 1,000 calls a month and 20 a minute
            // per Chat model. Sign-up offers Google, GitHub or email.
            notes = "Free trial key: 1,000 requests a month and 20 a minute per model. " +
                "Make an account with Google, GitHub or email and the trial key is already " +
                "in the dashboard; no card. Trial keys are for evaluation, not production.",
            rateRestMinutes = 1L,
            dailyRestMinutes = 6 * 60L,
        ),
        Provider(
            id = "lightning",
            label = "Lightning AI",
            // Moved: the old https://lightning.ai/api/v1 answers HTTP 410
            // "moved" and says to point OpenAI-compatible clients here.
            // Checked 2026-12-26: GET /models on this address answers 200.
            baseUrl = "https://platform.lightning.ai/api/v1",
            freeTier = true,
            capability = Provider.Capability.CODE,
            defaultModel = "lightning-ai/deepseek-v4.1-flash",
            suggestions = listOf("lightning-ai/deepseek-v4.1-flash"),
            // Their inference page: a free starting allowance, no card, and a
            // free-tier pace of 15 requests a minute.
            notes = "Free starting tokens, no card: 15 requests a minute. It is a token " +
                "grant, not an endless free tier.",
            rateRestMinutes = 1L,
            dailyRestMinutes = 6 * 60L,
        ),
        Provider(
            id = "huggingface",
            label = "Hugging Face",
            baseUrl = "https://router.huggingface.co/v1",
            capability = Provider.Capability.CODE,
            modelsPath = "/models",
            // Their docs: base_url "https://router.huggingface.co/v1", the key
            // is an HF token, and the model id is "<repo>:<provider>" or
            // "<repo>:fastest". Not an owner-free route: free accounts get no
            // monthly credits, PRO (paid) gets $2 of them.
            suggestions = listOf(
                "deepseek-ai/DeepSeek-V4.1-Flash:fastest",
                "deepseek-ai/DeepSeek-V4.1-Flash:cheapest",
            ),
            notes = "OpenAI-compatible router over many providers; the key is a Hugging Face token. " +
                "Not a no-cost route: free accounts get no monthly credits — you buy credits, or PRO " +
                "gets $2 of them a month.",
        ),
        Provider(
            id = "custom",
            label = "Custom / self-hosted",
            baseUrl = "",
            capability = Provider.Capability.GENERAL,
            notes = "llama.cpp, vLLM, LM Studio on the LAN — anything with /chat/completions.",
        ),
    )

    /**
     * Order 10: Kilo's anonymous gateway. It answers without any key from the
     * owner, free models only, and is kept outside [presets] because that list
     * is the owner's keyed pool contract. Runtime routes append this real door
     * as the fallback after every keyed door.
     *
     * Sources (2026-12-20):
     *  - https://kilo.ai/docs/gateway/authentication — anonymous access is for
     *    free models only, limited to 200 requests per hour per IP.
     *  - https://ai-gateway.kilo.ai/api/v1/models — kilo-auto/free costs 0,
     *    supports tools, rotates free upstream models, and warns
     *    mayTrainOnYourPrompts=true. It is free access that can change or end;
     *    not a paid guarantee and not for secrets.
     */
    const val KILO_ID = "kilo"
    val keyless: Provider = Provider(
        id = KILO_ID,
        label = "Kilo AI Gateway (no key)",
        baseUrl = "https://ai-gateway.kilo.ai/api/v1",
        freeTier = true,
        capability = Provider.Capability.CODE,
        // Live 2026-12-20: this free id answers text and real tool_calls
        // anonymously. kilo-auto/free is kept as the next same-door model.
        defaultModel = "upstage/solar-mini-4-5-free",
        suggestions = listOf(
            "upstage/solar-mini-4-5-free",
            "kilo-auto/free",
            "recursive/flint-v1.1:free",
        ),
        notes = "No key needed: anonymous free models only, about 200 requests an hour " +
            "per IP. Free models: prompts may be logged and used to improve their " +
            "services. Free access can change or stop — do not send secrets.",
        authStyle = Provider.AuthStyle.NONE,
        needsKey = false,
        rateRestMinutes = 1L,
        dailyRestMinutes = 6 * 60L,
    )

    /**
     * Replacement for the two removed keyed doors (2026-12-26): no key, no
     * account, no card.
     *
     * Live checks on 2026-12-26: POST https://text.pollinations.ai/openai (and
     * /openai/chat/completions) answered HTTP 200 with no key and returned real
     * tool_calls; GET https://text.pollinations.ai/openai/models answered 200
     * with {"data":[{"id":"openai-fast"}]}. The reply's own "model" field named
     * different upstream models on different calls, so "openai-fast" is a
     * rotating alias. Their newer docs point at gen.pollinations.ai with a key
     * from a free account; this older anonymous address can change or stop.
     */
    const val POLLINATIONS_ID = "pollinations"
    val pollinations: Provider = Provider(
        id = POLLINATIONS_ID,
        label = "Pollinations (no key)",
        baseUrl = "https://text.pollinations.ai/openai",
        freeTier = true,
        capability = Provider.Capability.GENERAL,
        defaultModel = "openai-fast",
        suggestions = listOf("openai-fast"),
        notes = "No key needed. The older text.pollinations.ai address answered without one " +
            "(checked 2026-12-26), including tool calls. The reply may name a different " +
            "model — the alias rotates. Their current docs use a free account key, and this " +
            "anonymous door can change or stop — do not send secrets.",
        authStyle = Provider.AuthStyle.NONE,
        needsKey = false,
        rateRestMinutes = 1L,
        dailyRestMinutes = 6 * 60L,
    )

    /** Every shipped door that needs no key, best-ranked alias first. */
    val keylessDoors: List<Provider> = listOf(keyless, pollinations)

    fun byId(id: String): Provider? =
        presets.firstOrNull { it.id == id } ?: keylessDoors.firstOrNull { it.id == id }

    /** Every shipped door a runtime can offer, keyed presets first, keyless last. */
    fun allDoors(): List<Provider> = presets + keylessDoors

    /** The preset the app starts on; an unknown or legacy id lands here too. */
    fun orDefault(id: String): Provider = byId(id) ?: byId(DEFAULT_ID)!!

    /** A preset, or an ad-hoc provider at the address the owner typed. */
    fun byIdOrCustom(id: String, baseUrl: String): Provider {
        val preset = byId(id)
        // The "custom" chip is a preset with a blank address. Its address is
        // whatever the owner saved; returning the blank preset made Refresh
        // list build a schemeless URL ("Expected URL scheme http or https").
        if (preset != null && preset.baseUrl.isNotBlank()) return preset
        return Provider.custom(
            baseUrl.trim(),
            preset?.label ?: if (id.isBlank()) "your provider" else id,
        )
    }

    /** Presets first, then any provider the owner added. */
    fun all(custom: Provider? = null): List<Provider> =
        if (custom == null) presets else presets + custom

    /**
     * The one address builder. The old code appended "/chat/completions" in
     * two places and trimmed a trailing slash in only one of them, so an
     * address typed with a trailing slash passed the test call and failed at
     * task time. Everything goes through here now.
     */
    fun chatCompletionsUrl(baseUrl: String): String {
        val base = baseUrl.trim().trimEnd('/')
        // The owner may paste the full endpoint; never double the path.
        return if (base.endsWith("/chat/completions")) base else base + "/chat/completions"
    }

    /**
     * Where meaning vectors are requested. Same base as chat, `/embeddings`
     * path — the OpenAI-compatible shape OpenRouter and Hugging Face serve.
     */
    fun embeddingsUrl(baseUrl: String): String {
        val base = baseUrl.trim().trimEnd('/')
        return if (base.endsWith("/embeddings")) base else base + "/embeddings"
    }

    fun modelsUrl(baseUrl: String, modelsPath: String = "/models"): String {
        val raw = modelsPath.trim()
        // A vendor whose model list lives on another API path names the full
        // address; it is used as it stands.
        if (raw.startsWith("https://")) return raw
        val base = baseUrl.trim().trimEnd('/')
        val path = if (raw.startsWith("/")) raw else "/$raw"
        // OpenRouter and friends already include /v1; modelsPath is relative to it.
        return base + path
    }
}
