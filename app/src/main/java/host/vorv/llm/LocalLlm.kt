package host.vorv.llm

import android.content.Context
import android.util.Log
import com.geniex.sdk.LlmWrapper
import com.geniex.sdk.bean.ChatMessage
import com.geniex.sdk.bean.ComputeUnitValue
import com.geniex.sdk.bean.GenerationConfig
import com.geniex.sdk.bean.LlmCreateInput
import com.geniex.sdk.bean.LlmStreamResult
import com.geniex.sdk.bean.ModelConfig
import com.geniex.sdk.bean.SamplerConfig
import host.vorv.tools.Attempt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 0.9.48: run [block] and, as soon as its coroutine enters cancellation, call
 * [stop]. GenieX's flow blocks in native generate() and does not notice
 * cancellation; stopStream() must be called while the job is cancelling, not
 * after it completes. The stop runs off the caller's thread.
 */
internal suspend fun <T> withNativeStopOnCancel(
    stop: suspend () -> Unit,
    block: suspend () -> T,
): T = coroutineScope {
    val noStop = java.util.concurrent.atomic.AtomicBoolean(false)
    // A child watcher is cancelled the moment the parent coroutine is
    // cancelled. Its finally block runs even while the parent is blocked in
    // native generation, which is the one place a coroutine cancellation
    // callback cannot wait for body completion.
    val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } finally {
            if (!noStop.get()) {
                withContext(NonCancellable) {
                    Attempt.of("stop the local generation after cancellation") { stop() }
                }
            }
        }
    }
    try {
        try {
            val out = block()
            currentCoroutineContext().ensureActive()
            noStop.set(true)
            out
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // A normal failure after the stream ended is not a user stop.
            noStop.set(true)
            throw e
        }
    } finally {
        watcher.cancel()
    }
}

/**
 * Local LLM - real on-device inference via Qualcomm GenieX on the S25's Hexagon NPU.
 *
 * BACKEND: AAR at repo1.maven.org/maven2/com/qualcomm/qti/geniex-android/0.10.0
 * - Bundles libggml-hexagon.so + libQnnHtpV81.so + libggml-htp-v81.so
 *   for the S25 Snapdragon 8 Elite for Galaxy Hexagon NPU (HTP v81).
 * - Also bundles libggml-opencl.so (Adreno GPU) and libggml-cpu.so (CPU)
 *   as automatic fallbacks.
 * - Loads standard GGUF files at runtime via the llama_cpp plugin.
 *
 * MODEL:
 * - OmniCoder-9B Q4_0, 5,313,356,096 bytes (5.31 GB), from
 *   Tesslate/OmniCoder-9B-GGUF. It is the only on-device model.
 *
 * COMPUTE: compute_unit=NPU via ComputeUnitValue.NPU.value.
 *
 * Throughput is reported live per-generation via
 * LlmStreamResult.Completed.profile.decodingSpeed (Double, tok/s).
 * Surfaced via onTelemetry to the kernel trace UI. Never fabricated.
 */
class LocalLlm(
    private val appContext: Context,
    private val modelChoice: ModelChoice,
    private val displayLabel: String = "OmniCoder-9B (NPU, offline)",
) : Llm {

    @Volatile private var cpuFallback = false

    /** Window the engine actually built, or 0 when nothing is loaded. */
    @Volatile private var loadedCtx = 0

    /** The usable window learned from a prompt-too-long refusal (0 = use loadedCtx). */
    @Volatile private var usableCtx = 0

    /** What GenieX cached last: prompt + generated text, for safe reset decisions. */
    @Volatile private var lastFormatted = ""
    @Volatile private var lastRawText = ""
    @Volatile private var forceReset = true

    /** The file the engine was actually built from (trained generation or base). */
    @Volatile private var loadedModelPath = ""

    /** Set when a trained generation was the first choice and would not load. */
    @Volatile private var championFailure: String? = null

    /** Which of the owner's own generations is answering, if any (0 = none). */
    @Volatile private var servingGeneration: Int = 0

    /**
     * Says what is actually answering. Never claims NPU after a fallback, and
     * never implies the owner's trained model is answering when it is not.
     */
    override val label: String
        get() {
            val silicon = if (cpuFallback) " (CPU fallback)" else ""
            val failed = championFailure
            val usable = usableCtx.takeIf { it > 0 && it < loadedCtx }
            val window = when {
                usable != null -> " — $usable-token usable window"
                loadedCtx in 1 until N_CTX -> " — $loadedCtx-token window"
                else -> ""
            }
            return when {
                failed != null -> "$displayLabel$silicon — trained generation did not load ($failed)"
                servingGeneration > 0 -> "your trained model, generation $servingGeneration$silicon$window"
                else -> "$displayLabel$silicon$window"
            }
        }

    /** The trained generation now answering, or 0. Read by the header and the Brain screen. */
    fun trainedGeneration(): Int = servingGeneration

    /**
     * Prompt budget of the window that is actually loaded, without the tool
     * roster (GenieX fixes nCtx at load; the NPU may grant less than [N_CTX]).
     * Engines that render tools into the prompt use [promptBudget] instead.
     */
    override val contextTokenBudget: Int
        get() = promptBudgetFor(windowOrFull(), MAX_OUTPUT_TOKENS, TEMPLATE_MARGIN, 0)

    /**
     * Audit (field, 2026-11-22): the phone reported "prompt budget 5896 after
     * compaction" and then "the prompt is about 7971 tokens" on the same call.
     * Both numbers were true: 5896 counted message text, 7971 was what the
     * template built once the tool schemas were rendered into it. The roster
     * is prompt, so it is paid for before the history gets its share.
     */
    override fun promptBudget(tools: List<Llm.ToolSpec>): Int {
        val window = windowOrFull()
        return promptBudgetFor(
            window, MAX_OUTPUT_TOKENS, TEMPLATE_MARGIN,
            toolRosterTokens(fitTools(tools, window)),
        )
    }

    /**
     * Loading the model, so [promptBudget] is answered from a real window.
     * Without this the budget before the first call assumed [N_CTX] while the
     * load could settle at [FALLBACK_N_CTX] — the same lie, one step earlier.
     */
    override suspend fun prepare() {
        ensureLoaded()
    }

    /**
     * The window actually allocated — the NPU can grant less than [N_CTX].
     * Before a load, and after [release], nothing is loaded: the honest
     * answer is the smallest window the next load may settle for, never the
     * biggest one it might have got.
     */
    private fun windowOrFull(): Int {
        val requested = effectiveWindow(loadedCtx)
        val usable = usableCtx
        return if (usable > 0) minOf(requested, usable) else requested
    }

    /** The real ceiling: GenerationConfig.maxTokens below. */
    override val maxOutputTokens: Int get() = MAX_OUTPUT_TOKENS

    /**
     * C-2 (code review, 2026-11-20): a slow phone can spend a minute per
     * hundred tokens, so the cloud-shaped 240 s wall would cut honest local
     * work. This is a backstop against a wedged engine, not a pace target.
     */
    override val callBudgetMs: Long get() = 30 * 60_000L

    /** Which ModelChoice this engine instance wraps (used by ModelRepository). */
    val modelId: String get() = modelChoice.id

    companion object {
        /**
         * Context the engine allocates, largest rung first.
         *
         * 4096 was too small for this agent: the system prompt alone is ~2.7 KB
         * and the tool roster ~2.3 KB, and the chat template renders the tool
         * SCHEMAS on top of that — so "input prompt too long" could fire on a
         * three-word message. 8192 gave the prompt room but only ~3800 tokens
         * of it once the reply, the template and the roster are paid for, so
         * the owner asked for 10 000+: this ladder tops out at 16384, which
         * leaves ~12 000 tokens of history.
         *
         * The cost is the KV cache, and it is knowable from the GGUF itself.
         * qwen35 is a hybrid: "full_attention_interval = 4" means only 8 of the
         * 32 blocks keep a KV cache (llama.cpp's qwen3next graph allocates KV
         * only for the non-recurrent layers; the other 24 hold a fixed
         * recurrent state of ~27 MB in total). So the cache is
         * 8 x 4 KV heads x (256 + 256) x 2 bytes = 32 KiB per token:
         * 8192 = 256 MiB, 16384 = 512 MiB. Weights (5.31 GB) dominate, which is
         * why the gate below is about free RAM, not about the window.
         */
        const val N_CTX = 16_384
        /** Window tried when the larger ones cannot be allocated. */
        const val FALLBACK_N_CTX = 4_096
        /** Output reserve: file_write payloads need 2048 (audit M-1). */
        const val MAX_OUTPUT_TOKENS = 2048
        /** Chat template + BOS/EOS overhead measured on a 2-message prompt. */
        const val TEMPLATE_MARGIN = 248
        /** Prompt tokens the kernel may use: the rest of the window. */
        const val CONTEXT_BUDGET = N_CTX - MAX_OUTPUT_TOKENS - TEMPLATE_MARGIN
        /** Below this much room left for a reply, the prompt itself is the problem. */
        const val MIN_OUTPUT_TOKENS = 256
        /** The kernel's own heuristic (CognitiveKernel: chars/4 ≈ tokens). */
        const val CHARS_PER_TOKEN = 4.0
        /** Tokens kept clear so the estimate can never be exactly at the edge. */
        const val PROMPT_SAFETY = 64
        /** A tool description shown to the phone model is cut to one short sentence. */
        const val MAX_TOOL_DESCRIPTION_CHARS = 120
        /** The roster may take at most this many prompt tokens... */
        const val TOOL_ROSTER_MAX_TOKENS = 2_500
        /** ...and no more than this fraction of the loaded window. */
        const val TOOL_ROSTER_WINDOW_DIVISOR = 4
        /** Fits tried per call: stated window, then 3/4 of it, until it fits. */
        const val MAX_FIT_ATTEMPTS = 4

        /** Order in which tools survive a fit: the ones a task needs first. */
        private val LOCAL_TOOL_PRIORITY = listOf(
            "file_list", "file_read", "file_write", "shell", "computer_run",
            "python_exec", "memory_recall", "memory_write", "web_search", "web_fetch",
            "crash_logs", "js_exec", "app_intent", "notify", "brain", "linux_run",
            "native_test", "browser_automate", "schedule", "schedule_cancel",
            "memory_web", "web_test", "build_app", "self_fix", "self_update",
        )

        /** One call fitted to the window: what to send, and the room left for the reply. */
        data class CallFit(
            val messages: List<Llm.Message>,
            val tools: List<Llm.ToolSpec>,
            val promptTokens: Int,
            val replyTokens: Int,
            val toolsKept: Int,
            val toolsDropped: Int,
            val messagesTrimmed: Int,
        )

        fun estimateTextTokens(text: String): Int =
            if (text.isEmpty()) 0
            else kotlin.math.ceil(text.length / CHARS_PER_TOKEN).toInt()

        private fun messageChars(m: Llm.Message): Int =
            m.content.length + m.toolCalls.sumOf { it.arguments.length + it.name.length }

        fun messageTokens(messages: List<Llm.Message>): Int =
            if (messages.isEmpty()) 0
            else kotlin.math.ceil(messages.sumOf(::messageChars) / CHARS_PER_TOKEN).toInt()

        /** One short sentence (<= maxChars) for a small phone model. */
        fun shortenDescription(text: String, maxChars: Int = MAX_TOOL_DESCRIPTION_CHARS): String {
            val clean = text.replace(Regex("\\s+"), " ").trim()
            if (clean.isEmpty() || clean.length <= maxChars) return clean
            val sentence = Regex("^.*?[.!?](?=\\s|$)").find(clean)?.value?.trim()
            if (sentence != null && sentence.length <= maxChars) return sentence
            val clipped = clean.take(maxChars)
            val wordCut = clipped.substringBeforeLast(' ', clipped).trimEnd(' ', ',', ';', ':')
            val base = if (wordCut.length >= maxChars / 2) wordCut else clipped.trimEnd()
            return base + "…"
        }

        /**
         * The tools a phone prompt can afford: descriptions shortened, priority
         * tools kept in order until the roster cap is reached, the rest dropped.
         */
        fun fitTools(tools: List<Llm.ToolSpec>, window: Int = N_CTX): List<Llm.ToolSpec> {
            if (tools.isEmpty()) return emptyList()
            val cap = minOf(TOOL_ROSTER_MAX_TOKENS, window / TOOL_ROSTER_WINDOW_DIVISOR)
            if (cap <= 0) return emptyList()
            fun priority(name: String): Int =
                LOCAL_TOOL_PRIORITY.indexOf(name).let { if (it < 0) LOCAL_TOOL_PRIORITY.size else it }
            val ordered = tools.withIndex()
                .sortedWith(compareBy({ priority(it.value.name) }, { it.index }))
                .map { it.value }
            val kept = ArrayList<Llm.ToolSpec>()
            for (spec in ordered) {
                val short = spec.copy(description = shortenDescription(spec.description))
                if (toolRosterTokens(kept + short) <= cap) kept.add(short)
            }
            return kept
        }

        /**
         * GenieX caches the prompt prefix across calls. A prompt that strictly
         * extends the last prompt + generated text reuses it safely; anything
         * else needs LlmWrapper.reset(), or stale KV/recurrent state makes
         * prefill overflow even when the token arithmetic fits.
         */
        fun needsEngineReset(lastPrompt: String, lastGenerated: String, nextPrompt: String): Boolean {
            if (lastPrompt.isEmpty()) return true
            return !nextPrompt.startsWith(lastPrompt + lastGenerated)
        }

        private fun trimMessageToFit(m: Llm.Message, roomChars: Int): Llm.Message? {
            val overhead = m.toolCalls.sumOf { it.arguments.length + it.name.length }
            val room = roomChars - overhead
            if (room <= 8) return null
            if (m.content.length <= room) return m
            val marker = "…(trimmed to fit)"
            if (room <= marker.length) return m.copy(content = m.content.take(room))
            return m.copy(content = m.content.take(room - marker.length) + marker)
        }

        /**
         * Keep the system message and newest turns inside tokenBudget. Old
         * history is dropped first; when trimNewest is true, the newest turn
         * itself is trimmed so the current task is never silently dropped.
         */
        private fun fitMessages(
            messages: List<Llm.Message>,
            tokenBudget: Int,
            trimNewest: Boolean,
        ): List<Llm.Message>? {
            val budgetChars = tokenBudget * CHARS_PER_TOKEN.toInt()
            if (budgetChars <= 0) return null
            val system = messages.firstOrNull { it.role == "system" }
            val rest = if (system != null) messages.filter { it !== system } else messages
            var used = system?.let(::messageChars) ?: 0
            if (system != null && used > budgetChars) return null
            val kept = ArrayDeque<Llm.Message>()
            for (m in rest.asReversed()) {
                val room = budgetChars - used
                val s = messageChars(m)
                if (s <= room) {
                    kept.addFirst(m)
                    used += s
                    continue
                }
                if (kept.isEmpty() && trimNewest) {
                    if (m.role == "tool") {
                        val idx = rest.indexOfLast { it === m }
                        val caller = if (idx > 0) {
                            rest.subList(0, idx)
                                .lastOrNull { it.role == "assistant" && it.toolCalls.isNotEmpty() }
                        } else null
                        val callerChars = caller?.let(::messageChars) ?: 0
                        if (caller != null && room > callerChars + 16) {
                            kept.addFirst(caller)
                            used += callerChars
                            trimMessageToFit(m, budgetChars - used)?.let {
                                kept.addLast(it)
                                used += messageChars(it)
                            }
                        } else {
                            val newestNonTool = rest.asReversed().firstOrNull { it.role != "tool" }
                            if (newestNonTool != null) {
                                trimMessageToFit(newestNonTool, room)?.let {
                                    kept.addFirst(it)
                                    used += messageChars(it)
                                }
                            }
                        }
                    } else {
                        trimMessageToFit(m, room)?.let {
                            kept.addFirst(it)
                            used += messageChars(it)
                        }
                    }
                }
                break
            }
            while (kept.isNotEmpty() && kept.first().role == "tool") kept.removeFirst()
            return if (system != null) listOf(system) + kept.toList() else kept.toList()
        }

        /**
         * Fit one call to [window]: shorten tool descriptions, keep only the
         * tools that fit, trim old history, keep the full 2048 reply allowance
         * when there is room, and otherwise cap the reply to the room left.
         * Returns null only when even the system prompt cannot fit.
         */
        fun planCall(
            window: Int,
            messages: List<Llm.Message>,
            tools: List<Llm.ToolSpec>,
        ): CallFit? {
            if (window <= 0 || messages.isEmpty()) return null
            val maxPrompt = window - MIN_OUTPUT_TOKENS - PROMPT_SAFETY
            if (maxPrompt <= 0) return null
            var fittedTools = fitTools(tools, window)
            var toolTokens = toolRosterTokens(fittedTools)
            if (toolTokens + TEMPLATE_MARGIN > maxPrompt) {
                fittedTools = emptyList()
                toolTokens = 0
            }
            val fixed = toolTokens + TEMPLATE_MARGIN
            val maxMessageTokens = maxPrompt - fixed
            if (maxMessageTokens <= 0) return null
            val newest = messages.lastOrNull { it.role != "system" }
            val fullReplyBudget = window - fixed - MAX_OUTPUT_TOKENS - PROMPT_SAFETY
            var fitted: List<Llm.Message>? = null
            if (fullReplyBudget > 0) {
                val candidate = fitMessages(messages, fullReplyBudget, trimNewest = false)
                if (candidate != null &&
                    (newest == null || candidate.any { it === newest }) &&
                    messageTokens(candidate) <= fullReplyBudget
                ) {
                    fitted = candidate
                }
            }
            if (fitted == null) {
                fitted = fitMessages(messages, maxMessageTokens, trimNewest = true) ?: return null
            }
            if (newest != null && fitted.none { m ->
                    m === newest ||
                        (m.role == newest.role &&
                            (newest.content.isEmpty() || m.content.startsWith(newest.content.take(16))))
                }
            ) return null
            val promptTokens = messageTokens(fitted) + fixed
            if (promptTokens > maxPrompt) return null
            val reply = replyTokensFor(promptTokens, window) ?: return null
            return CallFit(
                messages = fitted,
                tools = fittedTools,
                promptTokens = promptTokens,
                replyTokens = reply,
                toolsKept = fittedTools.size,
                toolsDropped = tools.size - fittedTools.size,
                messagesTrimmed = (messages.size - fitted.size).coerceAtLeast(0),
            )
        }

        /** Plain, actionable message when the phone model still cannot fit the call. */
        fun tooBigMessage(
            window: Int,
            promptTokens: Int,
            replyTokens: Int,
            toolsKept: Int,
            toolsDropped: Int,
            engineSaid: String,
        ): String =
            "The phone model cannot fit this request even after shortening the tool descriptions, " +
                "keeping only the tools that fit and trimming old history: the prompt needed " +
                "~$promptTokens tokens with a $replyTokens-token reply allowance in a $window-token " +
                "window ($toolsKept tools kept, $toolsDropped dropped). GenieX said: $engineSaid. " +
                "What to do: start a new chat or send a shorter message, free memory on the phone " +
                "so the full window loads, or choose a cloud model in Setup if you have a key. " +
                "Nothing was run or changed."

        /**
         * Output allowance that fits the rest of the window, or null when the
         * prompt leaves no usable room. Pure, so the arithmetic is pinned by a
         * unit test instead of only discovered on a phone.
         */
        fun replyTokensFor(promptTokens: Int, ctx: Int): Int? {
            val room = ctx - promptTokens - PROMPT_SAFETY
            return if (room < MIN_OUTPUT_TOKENS) null else minOf(MAX_OUTPUT_TOKENS, room)
        }

        /**
         * Prompt tokens the tool roster itself costs. The chat template renders
         * every schema into the prompt, so this is prompt the history cannot
         * have. Pure and measured with the same chars/token rule the kernel
         * uses, so both sides count the same way.
         */
        fun toolRosterTokens(tools: List<Llm.ToolSpec>): Int =
            if (tools.isEmpty()) 0
            else kotlin.math.ceil(buildToolsJson(tools).length / CHARS_PER_TOKEN).toInt()

        /**
         * What is left for messages once the reply, the template and the tool
         * roster are paid for. Never negative: a roster that alone exceeds the
         * window leaves zero, which the caller reports instead of folding
         * history forever.
         */
        fun promptBudgetFor(window: Int, replyReserve: Int, templateMargin: Int, toolTokens: Int): Int =
            (window - replyReserve - templateMargin - toolTokens).coerceAtLeast(0)

        /**
         * Windows to try, largest first, for a device with [totalRamBytes].
         * 16384 needs room for the 5.31 GB of weights plus 512 MiB of KV cache
         * plus Android itself, so it is only attempted on an 11 GB device or
         * better; an 8 GB phone keeps the 8192 rung it already ran. 4096 is always
         * the last rung: a small window beats no engine at all. Pure, so the
         * gate is pinned by a test instead of discovered by an OOM on a phone.
         */
        /**
         * The window the budget is measured against. With nothing loaded the
         * answer is the smallest window the next load may settle for, so the
         * kernel never compacts for a window the engine might not get.
         */
        fun effectiveWindow(loadedCtx: Int, fallback: Int = FALLBACK_N_CTX): Int =
            if (loadedCtx > 0) loadedCtx else fallback

        fun contextLadder(totalRamBytes: Long): List<Int> {
            // RAM is sold and reported in decimal GB: a "12 GB" phone reports a
            // MemTotal of about 11.4 GB, which is only 10.6 GiB. Comparing GiB
            // against an 11.0 bar therefore gave the owner's 12 GB phone the
            // 8192 rung, the window this agent had already outgrown — the fix
            // for the prompt budget could never be measured on the phone it
            // was written for. The gate is "11 GB or better", in GB.
            val gb = totalRamBytes / 1_000_000_000.0
            val ladder = ArrayList<Int>(3)
            if (gb >= 11.0) ladder.add(16_384)
            if (gb >= 7.0) ladder.add(8_192)
            ladder.add(FALLBACK_N_CTX)
            return ladder
        }

        /** The roster as the chat template receives it: part of the prompt. */
        internal fun buildToolsJson(tools: List<Llm.ToolSpec>): String {
            val arr = com.google.gson.JsonArray()
            tools.forEach { spec ->
                arr.add(com.google.gson.JsonObject().apply {
                    addProperty("type", "function")
                    add("function", com.google.gson.JsonObject().apply {
                        addProperty("name", spec.name)
                        addProperty("description", spec.description)
                        add("parameters", spec.parameters)
                    })
                })
            }
            return arr.toString()
        }

        /**
         * Layers to offload for a compute unit. GenieX's ModelConfig documents
         * -1 as "all layers" and 0 as "none"; its JNI forces 0 for CPU. Asking
         * for the NPU while passing 0 offloaded nothing, so the build that
         * called itself "NPU" was really running on the CPU.
         */
        fun gpuLayersFor(unit: String?): Int =
            if (unit == ComputeUnitValue.CPU.value) 0 else -1
    }

    @Volatile private var llmWrapper: LlmWrapper? = null

    var onTelemetry: ((tokensPerSecond: Double, generateMs: Double) -> Unit)? = null

    /**
     * Build (or reuse) the LlmWrapper. Idempotent.
     * Caller must guarantee the model has been pulled via ModelManager.pull().
     */
    /** #98: one load at a time. Two concurrent callers used to build two
     *  native engines and leak one; the generation lock only covers [step]. */
    private val loadLock = Mutex()

    private suspend fun ensureLoaded(): LlmWrapper = loadLock.withLock {
        llmWrapper?.let { return@withLock it }
        ModelManager.ensureInit()

        val paths = ModelManager.getPaths(modelChoice)
            ?: error("Model ${modelChoice.hfRepo} not pulled yet - call ModelManager.pull() first")

        // A GPU generation that won on this phone's own tests is tried first.
        // If it cannot load, the failure is said out loud and the base model
        // answers — a trained model that will not start is never a silent
        // downgrade and never an app that will not talk.
        val trained = trainedChampion()
        if (trained != null) {
            val built = buildEngine(trained.file, trained.tokenizer)
            if (built.isSuccess) {
                servingGeneration = trained.generation
                championFailure = null
                llmWrapper = built.getOrThrow()
                Log.i("Vorv/LocalLlm", "serving trained generation ${trained.generation} from ${trained.file}")
                return@withLock built.getOrThrow()
            }
            championFailure = built.exceptionOrNull()?.message ?: "unknown reason"
            Log.w(
                "Vorv/LocalLlm",
                "trained generation ${trained.generation} did not load (${championFailure}); using ${modelChoice.hfRepo}",
                built.exceptionOrNull(),
            )
            servingGeneration = 0
        }

        // Step 4: the Hexagon path can fail on a firmware or memory hiccup.
        // Falling back to CPU is correct; falling back SILENTLY is not, so the
        // label changes and the reason is logged (inside build()).
        val wrapper = buildEngine(paths.model_path, paths.tokenizer_path).getOrElse { failure ->
            throw IllegalStateException(
                "The on-device model could not start (${failure.message}).",
                failure,
            )
        }
        llmWrapper = wrapper
        return@withLock wrapper
    }

    /** The champion GPU generation, if one is recorded and its file still verifies. */
    private fun trainedChampion(): Trained? {
        val record = try {
            val root = host.vorv.learn.BrainPaths.dir(appContext)
            host.vorv.learn.GenerationStore(root).servingGpuModel()
                ?.let { it to java.io.File(root, it.artifactPath) }
        } catch (e: Exception) {
            Log.w("Vorv/LocalLlm", "could not read the generation index: ${e.message}", e)
            null
        } ?: return null
        if (!record.second.isFile) return null
        return Trained(record.first.id, record.second.absolutePath, tokenizer = null)
    }

    private data class Trained(val generation: Int, val file: String, val tokenizer: String?)

    /** One build attempt with an explicit model file, NPU then CPU. */
    private suspend fun buildEngine(modelPath: String, tokenizerPath: String?): Result<LlmWrapper> {
        fun input(unit: String?, ctx: Int) = LlmCreateInput(
            model_path = modelPath,
            tokenizer_path = tokenizerPath ?: "",
            config = ModelConfig(nCtx = ctx, nThreads = 4, nGpuLayers = gpuLayersFor(unit)),
            runtime_id = "llama_cpp",
            compute_unit = unit,
        )
        suspend fun attempt(unit: String?, ctx: Int): Result<LlmWrapper> {
            val built = LlmWrapper.builder().llmCreateInput(input(unit, ctx)).build()
            built.onSuccess {
                loadedModelPath = modelPath
                // The app states what it loaded, not what the menu hoped for.
                host.vorv.llm.BrainState.update {
                    it.copy(
                        localModelFile = java.io.File(modelPath).name,
                        localWindowTokens = ctx,
                        localComputeUnit = if (unit == ComputeUnitValue.NPU.value) "NPU" else "CPU",
                    )
                }
            }
            return built
        }

        // Largest window the device can hold first, NPU before CPU at each
        // rung. The label says which window won, because a 4096-token engine
        // that pretends to be 16384 is how "prompt too long" surprises the
        // owner again.
        val ladder = contextLadder(deviceTotalRamBytes())
        val failures = ArrayList<String>(ladder.size * 2)
        for (ctx in ladder) {
            val npu = attempt(ComputeUnitValue.NPU.value, ctx)
            if (npu.isSuccess) {
                // #99: a CPU fallback from an earlier build is not a fact about
                // this one — the label must say NPU again when the NPU answers.
                cpuFallback = false
                loadedCtx = ctx
                usableCtx = ctx
                return npu
            }
            failures.add("NPU $ctx: ${npu.exceptionOrNull()?.message}")
            Log.w("Vorv/LocalLlm", "NPU build at $ctx failed (${npu.exceptionOrNull()?.message}); trying CPU", npu.exceptionOrNull())

            val cpu = attempt(ComputeUnitValue.CPU.value, ctx)
            if (cpu.isSuccess) {
                cpuFallback = true
                loadedCtx = ctx
                usableCtx = ctx
                Log.w("Vorv/LocalLlm", "running on CPU at $ctx tokens of context")
                return cpu
            }
            failures.add("CPU $ctx: ${cpu.exceptionOrNull()?.message}")
            Log.w("Vorv/LocalLlm", "CPU build at $ctx failed (${cpu.exceptionOrNull()?.message}); trying the next window", cpu.exceptionOrNull())
        }
        cpuFallback = false
        return Result.failure(
            IllegalStateException("no window in $ladder would load — " + failures.joinToString("; ")),
        )
    }

    /** Total RAM, the budget the KV cache has to come out of. */
    private fun deviceTotalRamBytes(): Long = try {
        val am = appContext.getSystemService(android.content.Context.ACTIVITY_SERVICE)
            as android.app.ActivityManager
        val info = android.app.ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        info.totalMem
    } catch (e: Exception) {
        Log.w("Vorv/LocalLlm", "could not read total RAM (${e.message}); assuming 8 GB", e)
        8L * 1024 * 1024 * 1024
    }

    /**
     * L-10 (code review, 2026-11-20): one llama.cpp context, one generation.
     * Nothing in this class serialised [ensureLoaded] or
     * `generateStreamFlow` — it was safe only because the ViewModel's busy
     * flag and ModelRepository's lock happened to keep a second caller away.
     * A Brain probe, a WorkManager job or the healer running beside a chat
     * would drive the same native context from two coroutines, which is
     * garbled output or a native crash, not an error message. Generation is
     * serial on one engine anyway, so the lock costs nothing real.
     */
    private val engineLock = Mutex()

    override suspend fun step(messages: List<Llm.Message>, tools: List<Llm.ToolSpec>): Llm.LlmResponse =
        engineLock.withLock { generate(messages, tools) }

    override suspend fun stepStreaming(
        messages: List<Llm.Message>,
        tools: List<Llm.ToolSpec>,
        onDelta: suspend (String) -> Unit,
    ): Llm.LlmResponse =
        engineLock.withLock { generate(messages, tools, onDelta) }

    /**
     * 0.9.48 STOP: stop the native generation now. GenieX's generateStreamFlow
     * runs a blocking native generate() inside callbackFlow, so cancelling the
     * coroutine alone does not stop the tokens. stopStream() is the SDK's own
     * interrupt and is launched off the current thread.
     */
    fun stopGeneration() {
        val wrapper = llmWrapper ?: return
        CoroutineScope(Dispatchers.IO).launch {
            val result = Attempt.of("stop the local generation") { wrapper.stopStream() }
            result?.exceptionOrNull()?.let {
                Log.w("Vorv/LocalLlm", "stopStream failed: ${it.message}", it)
            }
        }
    }

    /** The actual turn; only ever called with [engineLock] held. */
    private suspend fun generate(
        messages: List<Llm.Message>,
        tools: List<Llm.ToolSpec>,
        onDelta: (suspend (String) -> Unit)? = null,
    ): Llm.LlmResponse {
        val wrapper = ensureLoaded()
        var fitWindow = windowOrFull()
        var attemptsLeft = MAX_FIT_ATTEMPTS

        while (true) {
            currentCoroutineContext().ensureActive()
            // Fit the prompt BEFORE GenieX sees it: shortened tool descriptions,
            // only the tools that fit, old history trimmed, reply capped to the
            // room left. The kernel's own compaction only knows message text;
            // this is the last gate that knows the rendered prompt.
            val fit = planCall(fitWindow, messages, tools)
            if (fit == null) {
                val promptTokens = messageTokens(messages) + toolRosterTokens(tools) + TEMPLATE_MARGIN
                val message = tooBigMessage(
                    window = fitWindow,
                    promptTokens = promptTokens,
                    replyTokens = MIN_OUTPUT_TOKENS,
                    toolsKept = 0,
                    toolsDropped = tools.size,
                    engineSaid = "the fixed system prompt is larger than the window",
                )
                BrainState.update { it.copy(lastRuntimeError = message) }
                throw PromptTooLargeException(message)
            }

            val geniexMessages = fit.messages.map { m ->
                ChatMessage(
                    role = m.role,
                    content = m.content,
                    toolCalls = m.toolCalls.map { tc ->
                        com.geniex.sdk.bean.ToolCall(
                            id = tc.id,
                            name = tc.name,
                            arguments = tc.arguments,
                        )
                    },
                    toolCallId = m.toolCallId ?: "",
                    toolName = "",
                )
            }.toTypedArray()

            val toolsJson = if (fit.tools.isEmpty()) "" else buildToolsJson(fit.tools)

            val templateResult = wrapper.applyChatTemplate(
                messages = geniexMessages,
                tools = toolsJson,
                enableThinking = false,
                // addGenerationPrompt defaults to true; parallelToolCalls defaults to true
            )
            val template = templateResult.getOrElse {
                error("GenieX applyChatTemplate failed: ${it.message}")
            }
            val formatted = template.formattedText
            val promptTokens = estimateTextTokens(formatted)
            BrainState.update { it.copy(lastPromptTokens = promptTokens) }

            val replyRoom = replyTokensFor(promptTokens, fitWindow)
            if (replyRoom == null) {
                if (attemptsLeft > 1) {
                    val next = fitWindow * 3 / 4
                    if (next >= 1024) {
                        fitWindow = next
                        attemptsLeft--
                        forceReset = true
                        lastFormatted = ""
                        lastRawText = ""
                        continue
                    }
                }
                val message = tooBigMessage(
                    window = fitWindow,
                    promptTokens = promptTokens,
                    replyTokens = MIN_OUTPUT_TOKENS,
                    toolsKept = fit.toolsKept,
                    toolsDropped = fit.toolsDropped,
                    engineSaid = "the rendered prompt leaves no room to answer",
                )
                BrainState.update { it.copy(lastRuntimeError = message) }
                throw PromptTooLargeException(message)
            }
            val replyTokens = minOf(fit.replyTokens, replyRoom)

            val generationConfig = GenerationConfig().apply {
                maxTokens = replyTokens
                samplerConfig = SamplerConfig().apply {
                    temperature = 0.2f
                    topP = 0.9f
                    topK = 40
                    seed = -1
                }
            }

            // GenieX v0.10.0 caches the prompt prefix across calls. Qwen3.5's
            // hybrid recurrent state cannot be rolled back safely, so a prompt
            // that does not strictly extend the last prompt + generated text
            // must start from a reset context or prefill can overflow even
            // when the prompt token count itself fits.
            if (forceReset || needsEngineReset(lastFormatted, lastRawText, formatted)) {
                wrapper.reset()
                forceReset = false
            }

            val sb = StringBuilder()
            var profile: com.geniex.sdk.bean.ProfilingData? = null
            var streamError: Throwable? = null
            var chunks = 0

            // 0.9.48 STOP: the GenieX flow's producer blocks in native
            // generate(); cancelling the collector alone leaves that call
            // running. Register the SDK's stopStream as soon as this coroutine
            // is cancelled so STOP (and the kernel's timeout) interrupts it.
            withNativeStopOnCancel(stop = { wrapper.stopStream() }) {
                wrapper.generateStreamFlow(
                    prompt = formatted,
                    config = generationConfig,
                ).collect { result ->
                    when (result) {
                        is LlmStreamResult.Token -> {
                            chunks++
                            sb.append(result.text)
                            if (onDelta != null && result.text.isNotEmpty()) onDelta(result.text)
                        }
                        is LlmStreamResult.Completed -> profile = result.profile
                        is LlmStreamResult.Error -> streamError = result.throwable
                    }
                }
            }

            val cause = streamError
            if (cause != null) {
                forceReset = true
                lastFormatted = ""
                lastRawText = ""
                // The engine refused a prompt the arithmetic said fits. Try a
                // smaller fitted call (3/4 of the window, then smaller) before
                // giving up — the true usable window may be less than stated.
                if (cause.isPromptTooLargeError() && attemptsLeft > 1) {
                    val next = fitWindow * 3 / 4
                    if (next >= 1024) {
                        fitWindow = next
                        attemptsLeft--
                        continue
                    }
                }
                val message = if (cause.isPromptTooLargeError()) {
                    tooBigMessage(
                        window = fitWindow,
                        promptTokens = promptTokens,
                        replyTokens = replyTokens,
                        toolsKept = fit.toolsKept,
                        toolsDropped = fit.toolsDropped,
                        engineSaid = cause.message ?: cause.javaClass.simpleName,
                    )
                } else {
                    "the on-device model (${java.io.File(loadedModelPath).name}, " +
                        "${if (cpuFallback) "CPU" else "NPU"}, window $fitWindow) could not take " +
                        "~$promptTokens prompt tokens with a $replyTokens-token reply allowance. " +
                        "GenieX said: ${cause.message}"
                }
                BrainState.update { it.copy(lastRuntimeError = message) }
                if (cause.isPromptTooLargeError()) throw PromptTooLargeException(message)
                throw IllegalStateException(message, cause)
            }

            profile?.let { p ->
                onTelemetry?.invoke(p.decodingSpeed, p.decodeTimeMs)
            }

            // An empty generation is a fact, not an answer. Say what the engine did
            // instead of showing a blank bubble or inventing a cause.
            val text = sb.toString().trim()
            if (text.isEmpty()) {
                forceReset = true
                lastFormatted = ""
                lastRawText = ""
                val report = profile?.let { p ->
                    "the engine reports ${p.generatedTokens} generated tokens, stop reason " +
                        "\"${p.stopReason}\" at %.1f tokens/s".format(p.decodingSpeed)
                } ?: "the engine sent no completion report"
                val message = "the on-device model (${java.io.File(loadedModelPath).name}, " +
                    "${if (cpuFallback) "CPU" else "NPU"}, window $fitWindow) produced no text: " +
                    "prompt ~$promptTokens tokens, reply allowance $replyTokens, $chunks stream chunks, " +
                    "$report. Nothing was put in the bubble because nothing was generated."
                BrainState.update { it.copy(lastRuntimeError = message) }
                throw IllegalStateException(message)
            }

            // A smaller window succeeded after a refusal: remember the usable
            // size so the next call fits to it directly instead of colliding
            // with the same wall again.
            if (fitWindow < loadedCtx) {
                usableCtx = fitWindow
                BrainState.update { it.copy(localWindowTokens = fitWindow) }
            }
            lastFormatted = formatted
            lastRawText = sb.toString()
            forceReset = false
            BrainState.update { it.copy(lastRuntimeError = null) }

            // #105: a reply cut off by the output ceiling used to be reported as a
            // COMPLETE answer, so the kernel's "[answer truncated…]" marker could
            // never appear for on-device output. The engine's own stop reason and
            // the token count are the evidence; nothing is inferred from the text.
            val stoppedAtCeiling = profile?.let { p ->
                p.stopReason.contains("length", ignoreCase = true) ||
                    p.stopReason.contains("max", ignoreCase = true) ||
                    p.generatedTokens >= replyTokens
            } == true

            // H1b: the parser needs the real tool roster so JSON DATA carrying a
            // "name" key on the bare/prose path is treated as an answer, not
            // hijacked into a phantom tool call. Only the tools the model was
            // actually shown can be called.
            return ToolCallParser.parse(text, fit.tools.map { it.name }.toSet(), complete = !stoppedAtCeiling)
        }
    }

    /**
     * Free native memory. MUST be called when swapping models or closing.
     * Failures are logged, not swallowed (audit finding M-11) — a failed
     * native destroy is the kind of thing you want in logcat when the next
     * LlmWrapper build mysteriously fails.
     */
    fun release() {
        llmWrapper?.let { w ->
            runCatching { w.close() }   // close() internally calls destroy()
                .onFailure {
                    Log.w("Vorv/LocalLlm", "native release() failed: ${it.message}", it)
                }
        }
        llmWrapper = null
        // Nothing is loaded any more, so no window may be quoted until the
        // next build reports one — and no generation, fallback or load failure
        // may be claimed either (#100). The old release left all three, so the
        // label could still say "your trained model, generation 3" after it was
        // unloaded.
        loadedCtx = 0
        usableCtx = 0
        lastFormatted = ""
        lastRawText = ""
        forceReset = true
        loadedModelPath = ""
        servingGeneration = 0
        championFailure = null
        cpuFallback = false
    }
}
