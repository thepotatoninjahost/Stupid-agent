package host.vorv.llm

import android.content.Context
import android.util.Log
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Single owner of the local LLM engine lifecycle (audit finding H-4).
 *
 * Before v0.6.0, three different code paths (model selection collector,
 * download completion, model deletion) could each call localLlm?.release()
 * while a task was mid-inference — releasing native memory out from under
 * a running generation. ModelRepository serializes every engine transition
 * behind one Mutex and refuses to swap while a task is running.
 */
class ModelRepository(
    private val appContext: Context,
    /**
     * 0.9.51 test seam: the real HTTP client the cloud engine uses. Production
     * passes none, so CloudLlm's guarded shared client is used. The end-to-end
     * harness passes a plain client so it can reach a localhost server.
     */
    private val cloudClient: okhttp3.OkHttpClient? = null,
) {

    private val mutex = Mutex()

    private var localLlm: LocalLlm? = null

    /** True while a kernel.run() is in flight. Set/cleared by AgentViewModel. */
    @Volatile
    var busy: Boolean = false
        private set

    /** Wired by the ViewModel so the UI shows real tok/s telemetry. */
    var onTelemetry: ((tokensPerSecond: Double, generateMs: Double) -> Unit)? = null

    /**
     * Returns the engine to use for a task. In local mode this lazily
     * (re)builds the LocalLlm if the selection changed since last use —
     * under the lock, so it can never race a concurrent swap.
     *
     * Cloud mode: one provider and one model, resolved by [BrainTarget]
     * (a blank address means the owner's default). When autoFallback is armed
     * and the local model is on disk it is wrapped in [FallbackLlm] — cloud
     * first, offline backup per step, so a mid-task signal drop degrades
     * instead of dying. The local engine is built/reused under the same
     * mutex (H-4 discipline).
     */
    suspend fun activeEngine(
        mode: String,
        apiKey: String,
        choice: ModelChoice,
        autoFallback: Boolean = true,
        baseUrl: String = "",
        customModel: String = "",
        providerFallbacks: List<host.vorv.llm.provider.ProviderChainLlm.Route> = emptyList(),
        onFailover: ((answeredBy: String, reason: String) -> Unit)? = null,
        // The pool's health table. ONE instance, owned by the ViewModel: a
        // fresh one per task forgot every rest time, so a used-up daily door
        // was knocked on again on the next send.
        router: host.vorv.llm.provider.ProviderRouter? = null,
    ): Llm = mutex.withLock {
        if (mode != "local") {
            // #106: the chosen provider's key was required before the provider
            // chain was even built, so an owner whose key lives on a fallback
            // provider was refused although the chain had a working route.
            val chainHasKey = providerFallbacks.any {
                !it.keyless && it.baseUrl.isNotBlank() && it.modelId.isNotBlank()
            }
            if (!chainHasKey) {
                require(apiKey.isNotBlank()) {
                    val doors = host.vorv.llm.provider.ProviderPool.providers()
                        .joinToString("; ") { "${it.label}: no key saved" }
                    "Cloud mode needs a provider key — add one in Setup. Doors with no key: $doors."
                }
            }
            // One address, one model. A blank address is the owner's default;
            // an address with no model is refused before a request is built.
            val target = host.vorv.llm.provider.BrainTarget.resolve(baseUrl, customModel)
            // Gate 0: every door in the pool this phone has a key for, in try
            // order. One closed door is a detour, and a single keyed door still
            // goes through the chain so its rest time and its plain sentence
            // are the same as everywhere else.
            val reachable: Llm = if (providerFallbacks.isNotEmpty()) {
                host.vorv.llm.provider.ProviderChainLlm(
                    routes = providerFallbacks,
                    router = router ?: host.vorv.llm.provider.ProviderRouter(),
                    engineFor = { route ->
                        CloudLlm(
                            apiKey = route.apiKey,
                            baseUrl = route.baseUrl,
                            modelName = route.modelId,
                            client = cloudClient,
                            provider = host.vorv.llm.provider.ProviderRegistry.byId(route.providerId),
                        )
                    },
                ).also { it.onFailover = onFailover }
            } else {
                host.vorv.llm.provider.BrainTarget.refusal(baseUrl, customModel)?.let {
                    throw IllegalStateException(it)
                }
                CloudLlm(apiKey, target.baseUrl, target.modelId, client = cloudClient)
            }
            if (!autoFallback || !ModelManager.isDownloaded(choice)) {
                return@withLock reachable
            }
            val local = localLlm?.takeIf { it.modelId == choice.id }
                ?: run {
                    // Different model resident (or none): release the old
                    // native engine before building the new one — no leak.
                    localLlm?.release()
                    buildEngine(choice).also { localLlm = it }
                }
            FallbackLlm(reachable, local)
        } else {
            val ready = ModelManager.isDownloaded(choice)
            require(ready) {
                "Local mode is selected but ${choice.displayName.substringBefore("(").trim()} isn't downloaded. " +
                    "Open Setup → Download local model, or switch to Cloud."
            }
            val existing = localLlm
            val local = if (existing != null && existing.modelId == choice.id) {
                existing
            } else {
                existing?.release()
                buildEngine(choice).also { localLlm = it }
            }
            if (!autoFallback) return@withLock local
            // The saved Setup choice stays local. If the on-phone model cannot
            // fit the prompt even after fitting, the same step may use the
            // online provider when a key is saved — never silently, because
            // FallbackLlm fires onEngineSwitch and reports lastEngineUsed.
            val chainHasKey = providerFallbacks.any {
                !it.keyless && it.baseUrl.isNotBlank() && it.modelId.isNotBlank()
            }
            val online: Llm? = when {
                providerFallbacks.isNotEmpty() && chainHasKey ->
                    host.vorv.llm.provider.ProviderChainLlm(
                        routes = providerFallbacks,
                        router = router ?: host.vorv.llm.provider.ProviderRouter(),
                        engineFor = { route ->
                            CloudLlm(
                                apiKey = route.apiKey,
                                baseUrl = route.baseUrl,
                                modelName = route.modelId,
                                client = cloudClient,
                                provider = host.vorv.llm.provider.ProviderRegistry.byId(route.providerId),
                            )
                        },
                    ).also { it.onFailover = onFailover }
                apiKey.isNotBlank() &&
                    host.vorv.llm.provider.BrainTarget.refusal(baseUrl, customModel) == null -> {
                    val target = host.vorv.llm.provider.BrainTarget.resolve(baseUrl, customModel)
                    CloudLlm(apiKey, target.baseUrl, target.modelId, client = cloudClient)
                }
                else -> null
            }
            rescueWithOnline(local, online)
        }
    }

    /**
     * Switch the selected local model. Refuses to run while a task is
     * in flight (the UI also disables the controls, but the repository
     * enforces it — the UI is not a security boundary).
     */
    suspend fun swapModel(choice: ModelChoice) {
        mutex.withLock {
            check(!busy) {
                "A task is running — wait for it to finish before switching models."
            }
            val current = localLlm
            if (current != null && current.modelId == choice.id) return@withLock
            current?.release()
            localLlm = null
            if (ModelManager.isDownloaded(choice)) {
                localLlm = buildEngine(choice)
            }
        }
    }

    /**
     * Delete a downloaded model from disk. If it's the active engine,
     * release it first (but only when no task is running).
     */
    suspend fun deleteModel(choice: ModelChoice) {
        mutex.withLock {
            val current = localLlm
            if (current != null && current.modelId == choice.id) {
                check(!busy) {
                    "A task is running on this model — wait for it to finish before deleting it."
                }
                current.release()
                localLlm = null
            }
            ModelManager.remove(choice)
        }
    }

    /** Whether an engine is currently instantiated for the given choice. */
    fun hasEngineFor(choiceId: String): Boolean = localLlm?.modelId == choiceId

    /** Release native memory now (ViewModel.onCleared / process trim). */
    suspend fun shutdown() {
        mutex.withLock {
            localLlm?.release()
            localLlm = null
        }
    }

    /**
     * Memory-pressure hook. Only releases when no task is running; the next
     * local-mode task rebuilds the engine lazily via [activeEngine].
     */
    suspend fun onTrimMemory() {
        if (busy) {
            Log.i(TAG, "onTrimMemory: task running, keeping engine alive")
            return
        }
        shutdown()
        Log.i(TAG, "onTrimMemory: released local engine early")
    }

    fun markBusy(value: Boolean) {
        busy = value
    }

    /**
     * 0.9.48 STOP: GenieX's streaming call blocks in native code and does not
     * observe coroutine cancellation by itself. Ask the resident local engine
     * to stop its current generation; the waiting coroutine then unwinds.
     */
    fun stopActiveGeneration() {
        localLlm?.stopGeneration()
    }

    /**
     * M-3 (code review, 2026-11): single-owner acquisition of the REPAIR
     * engine (self_fix / crash-dialog self-repair / crash analysis).
     *
     * Before this, every repair site constructed its own
     * `LocalLlm(appContext, bestRepairModel(), …)` DIRECTLY — outside this
     * repository, outside the mutex. Two consequences:
     *
     *  1. Lifecycle discipline (audit H-4: "ModelRepository serializes every
     *     engine transition behind one Mutex") silently had a hole: repair
     *     engines were born and died outside the ledger.
     *  2. Wasted NPU memory: when the resident engine IS the repair model
     *     (local mode with the one on-device model selected), the repair path
     *     STILL built a SECOND native engine for the same weights — two
     *     GenieX instances on the NPU at once, exactly the doubling the
     *     crash-dialog busy-check (N-L8) exists to prevent.
     *
     * Now the acquisition runs under the mutex, and when the resident
     * engine is already the best repair model it is REUSED (owned =
     * false — the repository keeps owning it; the caller must NOT release
     * it). Otherwise a dedicated engine is built under the lock and handed
     * to the caller with owned = true — release it in a finally block
     * exactly like the old direct construction did.
     *
     * Reuse only happens when the resident engine IS the repair model —
     * OmniCoder-9B. There is no weaker second model to fall back to.
     */
    suspend fun acquireRepairEngine(): RepairEngineHandle = mutex.withLock {
        val choice = ModelManager.bestRepairModel()
            ?: return RepairEngineHandle(null, owned = false)
        val resident = localLlm
        if (resident != null && resident.modelId == choice.id) {
            Log.i(TAG, "repair engine: reusing resident ${choice.id} (no second native instance)")
            RepairEngineHandle(resident, owned = false)
        } else {
            if (resident != null) {
                Log.i(TAG, "repair engine: ${choice.id} built alongside resident ${resident.modelId} " +
                    "(time-bounded: caller releases it after the heal)")
            }
            RepairEngineHandle(buildEngine(choice), owned = true)
        }
    }

    /** The result of [acquireRepairEngine]: the engine, and who owns it. */
    data class RepairEngineHandle(
        /** The repair engine, or null when no coder model is downloaded. */
        val llm: LocalLlm?,
        /**
         * True when the CALLER owns this engine and must [LocalLlm.release]
         * it in a finally block; false when it is the repository's resident
         * engine (reused) and releasing it would break the running task.
         */
        val owned: Boolean,
    )

    private fun buildEngine(choice: ModelChoice): LocalLlm {
        val llm = LocalLlm(
            appContext,
            choice,
            displayLabel = "${choice.displayName.substringBefore("(").trim()} (NPU, offline)",
        )
        llm.onTelemetry = onTelemetry
        return llm
    }

    companion object {
        private const val TAG = "Vorv/ModelRepository"

        /**
         * Wrap a local engine with an online rescue for prompt-too-long only.
         * No online engine (no key / no usable address) leaves the local
         * engine untouched. Pure and unit-tested; the saved mode is never
         * changed.
         */
        internal fun rescueWithOnline(local: Llm, online: Llm?): Llm =
            if (online == null) local
            else FallbackLlm(local, online, fallbackWhen = { it.isPromptTooLargeError() })
    }
}
