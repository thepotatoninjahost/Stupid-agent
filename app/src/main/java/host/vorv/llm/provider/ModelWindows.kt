package host.vorv.llm.provider

/**
 * What a model's context window really is, per model id.
 *
 * The app used to believe one flat number (100 000 tokens) for every cloud
 * model, and never subtracted what the request itself carries. Two sources
 * are used, in this order:
 *
 *  1. The provider's OWN model list. `GET /models` on OpenRouter and friends
 *     answers a `context_length` per model; [ModelCatalog] already parses it
 *     and the app already fetched the list for Setup. That number is a fact
 *     about the model, so it wins.
 *  2. The vendor's published window for the models Vorv ships with, below.
 *
 * Where neither is known the app uses [UNKNOWN_MODEL_WINDOW], which is
 * deliberately small: a budget that is too small costs a compaction, a budget
 * that is too big costs a task that dies at iteration 1 with a refusal.
 *
 * Sources (read 2026-12-30):
 *  - NVIDIA Nemotron 3 Ultra, "Context Length: Up to 1M tokens", and the
 *    serving note "**Context Length:** Defaults to 256k above. To use up to
 *    1M, set `VLLM_ALLOW_LONG_MAX_MODEL_LEN=1` and `--max-model-len 1048576`."
 *    — https://docs.api.nvidia.com/nim/reference/nvidia-nemotron-3-ultra-550b-a55b
 *    The default deployment window is therefore 262 144 tokens, not 1 000 000.
 */
object ModelWindows {
    /** Used when neither the provider's list nor the vendor's docs say. */
    const val UNKNOWN_MODEL_WINDOW = 32_768

    /** NVIDIA Nemotron 3 Ultra: 256k is the default served window. */
    const val NEMOTRON_3_ULTRA = 262_144

    /** NVIDIA Nemotron 3.5 Lightning (30B): the small free door. */
    const val NEMOTRON_3_5_LIGHTNING = 131_072

    /** NVIDIA Nemotron 3.5 Bolt (E4B): the legacy small door. */
    const val NEMOTRON_3_5_BOLT = 131_072

    /** NVIDIA Llama 3.3 Nemotron Super (49B). */
    const val NEMOTRON_SUPER_49B = 131_072

    /**
     * The window of one model id, or null when nothing is known about it —
     * the caller then uses [UNKNOWN_MODEL_WINDOW].
     */
    fun windowFor(modelId: String): Int? {
        val id = modelId.trim().lowercase()
        if (id.isBlank()) return null
        return when {
            id.contains("nemotron-3-ultra") -> NEMOTRON_3_ULTRA
            id.contains("nemotron-3.5-lightning") -> NEMOTRON_3_5_LIGHTNING
            id.contains("nemotron-3.5-bolt") -> NEMOTRON_3_5_BOLT
            id.contains("nemotron-super") -> NEMOTRON_SUPER_49B
            else -> null
        }
    }
}
