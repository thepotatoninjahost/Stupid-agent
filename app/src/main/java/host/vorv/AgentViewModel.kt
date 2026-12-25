package host.vorv

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import host.vorv.data.SecretsStore
import host.vorv.data.VorvDatabase
import host.vorv.data.VorvPrefs
import host.vorv.data.entity.AgentTask
import host.vorv.data.entity.Episode
import host.vorv.data.entity.Skill
import host.vorv.data.entity.ToolCall
import host.vorv.kernel.CognitiveKernel
import host.vorv.kernel.RoomKernelEventSink
import host.vorv.kernel.TraceStep
import host.vorv.llm.BrainChoice
import host.vorv.llm.BrainDoctor
import host.vorv.llm.BrainFacts
import host.vorv.llm.LlmHttpException
import host.vorv.llm.explainLlmFailure
import host.vorv.llm.CloudLlm
import host.vorv.llm.FallbackLlm
import host.vorv.llm.Llm
import host.vorv.llm.ModelChoice
import host.vorv.llm.ModelManager
import host.vorv.llm.ModelRepository
import host.vorv.watchdog.PatchRegistry
import host.vorv.tools.AppIntentTool
import host.vorv.tools.BrainTool
import host.vorv.tools.BrowserAutomateTool
import host.vorv.tools.ComputerTool
import host.vorv.tools.WebTestTool
import host.vorv.tools.BuildAppTool
import host.vorv.tools.LinuxRunTool
import host.vorv.tools.NativeTestTool
import host.vorv.tools.CrashLogsTool
import host.vorv.tools.FileListTool
import host.vorv.tools.FileReadTool
import host.vorv.tools.FileWriteTool
import host.vorv.tools.JsExecTool
import host.vorv.tools.MemoryRecallTool
import host.vorv.tools.MemoryWebTool
import host.vorv.tools.MemoryWriteTool
import host.vorv.tools.NotifyTool
import host.vorv.tools.PythonExecTool
import host.vorv.tools.ReminderRegistry
import host.vorv.tools.ScheduleCancelTool
import host.vorv.tools.ScheduleTool
import host.vorv.tools.SelfFixTool
import host.vorv.tools.SelfUpdateTool
import host.vorv.tools.SessionGrants
import host.vorv.tools.ShellTool
import host.vorv.tools.WebFetchTool
import host.vorv.tools.WebSearchTool
import host.vorv.tools.buildToolRoster
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit


class AgentViewModel(
    internal val db: VorvDatabase,
    internal val prefs: VorvPrefs,
    internal val secrets: SecretsStore,
    private val modelRepository: ModelRepository,
    internal val appContext: Context,
    /** Tests can inject a deterministic embedding seam; the app uses the saved provider. */
    private val webEmbedderOverride: host.vorv.knowledge.Embedder? = null,
    /**
     * Tests can inject the app-build routes; the app reads them from Setup and
     * the keyless Kilo door. Without this seam a ViewModel test with no saved
     * key would call the real keyless model over the internet (Order 11 saw a
     * unit test plan a live Notes app through Kilo).
     */
    private val appRoutesOverride: (() -> List<host.vorv.appbuild.AppBuildModel.Route>)? = null,
) : ViewModel() {

    /**
     * The pre-Order-11 six-argument shape, kept so code that builds the
     * ViewModel by reflection (KnowledgeWebRule3Test) still finds the
     * embedding seam it looks for.
     */
    constructor(
        db: VorvDatabase,
        prefs: VorvPrefs,
        secrets: SecretsStore,
        modelRepository: ModelRepository,
        appContext: Context,
        webEmbedderOverride: host.vorv.knowledge.Embedder?,
    ) : this(db, prefs, secrets, modelRepository, appContext, webEmbedderOverride, null)

    internal val reminderRegistry = ReminderRegistry(prefs)

    /**
     * 0.9.18 — provider health and the list of models a provider actually
     * serves. Both are off-device-testable classes; the ViewModel only wires
     * them to Setup.
     */
    private val router = host.vorv.llm.provider.ProviderRouter()
    private val catalog = host.vorv.llm.provider.ModelCatalog(
        okhttp3.OkHttpClient.Builder()
            .connectTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
            .dns(host.vorv.tools.NetworkGuard.PublicDns)
            .followRedirects(false)
            .build(),
    )

    /** Vorv's own computer: one instance, shared by the shell and linux_run. */
    internal val linuxSystem = host.vorv.linux.LinuxSystem(appContext)

    /**
     * Meaning for the knowledge web (docs/RULES.md rule 3): the owner's
     * existing cloud key, used for web nearness, seeding and recombination as
     * well as flat-memory recall. One instance is shared by the prompt path,
     * the learner and memory_web.
     */
    internal val knowledgeEmbedder: host.vorv.knowledge.Embedder = webEmbedderOverride ?: host.vorv.knowledge.CloudEmbedder(
        resolve = {
            val id = prefs.cloudProviderId.first()
                .ifBlank { host.vorv.llm.provider.ProviderRegistry.DEFAULT_ID }
            val provider = host.vorv.llm.provider.ProviderRegistry.byIdOrCustom(
                id,
                prefs.cloudBaseUrl.first(),
            )
            val key = secrets.keyFor(provider.id)
            if (key.isBlank()) {
                null
            } else {
                host.vorv.knowledge.CloudEmbedder.Route(
                    apiKey = key,
                    baseUrl = host.vorv.llm.provider.BrainTarget.baseFor(
                        prefs.cloudBaseUrl.first(),
                        provider.id,
                    ),
                    provider = provider,
                    model = host.vorv.knowledge.embeddingModelFor(provider.id),
                )
            }
        },
    )
    internal val knowledgeWebMeaning = host.vorv.knowledge.KnowledgeWebMeaning(
        db = db,
        embedder = knowledgeEmbedder,
        enabled = { prefs.meaningRecall.first() },
    )

    /**
     * Every patchable tool is built through [PatchRegistry] so an approved
     * patch can actually run. Constructing these directly was why a "patch
     * applied" notice was true on disk and false at runtime: the app kept
     * using its own copy of the class. Non-patchable tools are constructed
     * directly on purpose — the healer refuses to generate a patch for them.
     *
     * The roster itself lives in `tools/ToolRoster.kt` (0.9.37): one file whose
     * only job is to answer "which tools exist".
     */
    @Suppress("UNCHECKED_CAST")
    internal fun <T : host.vorv.tools.Tool> patched(fqcn: String, vararg args: Any?, make: () -> T): T =
        (PatchRegistry.create(host.vorv.tools.Tool::class.java, fqcn, *args) as T?) ?: make()

    /**
     * docs/PLAN-REASONING-CORE.md — task-scoped working memory, evidence-backed
     * beliefs, inference and the controller. It is used by send()/promptSection
     * on every real task, not a side module. Room keeps the beliefs and
     * procedures across process restarts.
     */
    internal val reasoningCore = host.vorv.reason.ReasoningCore(
        store = host.vorv.reason.RoomBeliefStore(db),
    )
    internal val skillLibrary = host.vorv.reason.SkillLibrary(
        host.vorv.reason.RoomProcedureStore(db),
    )

    private val tools: List<host.vorv.tools.Tool> = buildToolRoster()

    private val outputDir = File(appContext.cacheDir, "tool_outputs")

    // v0.8.0 — the knowledge web's learning half: every chat message and
    // every task outcome feeds the associative graph (owner spec,
    // 2026-11-09). All ingestion is wrapped in runCatching by the callers —
    // a failure to learn must NEVER fail a task.
    private val memoryLearner = host.vorv.knowledge.MemoryLearner(
        db.knowledgeGraphDao(),
        db.knowledgeDao(),
        knowledgeWebMeaning,
    )

    /** Once-per-process guard for the 0.9.60 knowledge-web repair. */
    @Volatile private var knowledgeWebRepairDone = false

    // Persistent task checkpoint: the running task's completed tool steps are
    // written after every call, so a process death leaves a resume point
    // instead of a lost task.
    internal val taskStateStore = host.vorv.kernel.TaskStateStore(appContext)
    @Volatile private var activeTaskState: host.vorv.kernel.TaskState? = null
    /** True when this task's prompt carried an interrupted checkpoint. */
    @Volatile private var resumedArchiveThisTask = false
    /** 0.9.49: arguments from the latest ToolStart, saved with its ToolEnd. */
    @Volatile private var pendingToolInput: String? = null

    // v0.6.8 dispatch: the kernel is created through PatchRegistry so a
    // verified, approved patch of CognitiveKernel actually RUNS (same-FQCN
    // classes under different classloaders are different runtime identities —
    // dispatching through the shared KernelApi interface is the only way a
    // patched kernel can be used). Falls back to the original on any failure.
    //
    // C-1 (code review, 2026-11): the field used to be typed CognitiveKernel
    // and re-cast the PatchRegistry result with `as? CognitiveKernel`. A
    // hot-patched class loads under its OWN ClassLoader, so it is never an
    // instanceof the original class — the cast always failed for a real
    // patch, the freshly built patched kernel was silently discarded, and
    // self-patch dispatch stayed dead code for the kernel no matter how
    // correct the generated patch was. `trace` and `emitTelemetry` now live
    // on KernelApi, so the field holds the interface type and there is no
    // cross-classloader cast left to fail.
    private val kernelEventSink = RoomKernelEventSink(db)
    private val sharedToolExecutor = host.vorv.kernel.ToolExecutor(
        tools,
        kernelEventSink,
        outputDir,
        skillLibrary,
    )
    private val kernel: host.vorv.kernel.KernelApi = run {
        val wrapped = host.vorv.watchdog.PatchRegistry.create(
            host.vorv.kernel.KernelApi::class.java,
            CognitiveKernel::class.java.name,
            kernelEventSink, tools, outputDir,
        ) ?: CognitiveKernel(kernelEventSink, tools, outputDir, sharedToolExecutor)
        host.vorv.reason.ReasoningKernel(
            wrapped = wrapped,
            core = reasoningCore,
            tools = tools,
            toolExecutor = sharedToolExecutor,
            skillLibrary = skillLibrary,
            eventSink = kernelEventSink,
        )
    }

    private val _state = MutableStateFlow(AgentState())
    val state: StateFlow<AgentState> = _state.asStateFlow()

    /** The one consent dialog: asked by a tool, answered by the screen, timed out as "no". */
    private val consent = host.vorv.agent.ConsentGate(_state)

    /**
     * v0.6.16 (field finding #5 — the missing stop button): the running
     * task's Job, kept so the user can CANCEL it. Before this, a task
     * could only run to its iteration cap or its multi-minute timeout —
     * the field recording shows a dead-shell retry loop the user could
     * not stop (the chat send button is disabled while busy, and typed
     * "stop" was silently dropped). Null when idle.
     */
    @Volatile
    private var currentTaskJob: kotlinx.coroutines.Job? = null

    /**
     * Order 10: STOP's plain "did not stop" sentence needs its own clock.
     * Queued on Dispatchers.IO, the watchdog starved whenever the shared pool
     * was saturated and the owner saw silence. One daemon thread does only
     * this one check.
     */
    private val stopWatchdogExecutor = java.util.concurrent.Executors
        .newSingleThreadScheduledExecutor { r ->
            Thread(r, "vorv-stop-watchdog").apply { isDaemon = true }
        }

    @Volatile
    private var stopWatchdogTask: ScheduledFuture<*>? = null

    /**
     * 0.9.48: task rows older than this belong to a dead process. A boot
     * diagnosis task started after construction must never be failed by the
     * startup cleanup that runs on a background thread.
     */
    private val bootStartedAt = System.currentTimeMillis()

    /** M1: serializer for chat-message citations (persisted as JSON). */
    private val chatGson = com.google.gson.Gson()

    /**
     * M1 (code review, 2026-11): fire-and-forget persistence of one chat
     * message. Failure to persist NEVER breaks the chat — the message still
     * appears; the honest trade-off is logged, not thrown.
     */
    private val learningStore by lazy { host.vorv.learn.LearningStore(db.learningDao()) }

    private fun persistChat(msg: ChatMessage) {
        // #176 — read the previous learnable assistant turn HERE, on the
        // caller's thread, from the ordered transcript. Two messages are
        // persisted by two IO coroutines, so a correction must not depend on
        // the earlier one having run first; and no pairing state survives in
        // process memory for a restart to lose.
        val previousAssistant = if (msg.role == "user") {
            _state.value.messages.lastOrNull { it.role == "assistant" && it.learnable }?.content
        } else {
            null
        }
        // A-22: a correction is the same request in new words, so the prior
        // USER turn is what it must be compared with — not the answer it is
        // correcting. Exclude this message, which may already be in state.
        val previousUser = if (msg.role == "user") {
            _state.value.messages
                .lastOrNull { it.role == "user" && it.learnable && it.id != msg.id }?.content
        } else {
            null
        }
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                db.chatMessageDao().insert(
                    host.vorv.data.entity.ChatMessageEntity(
                        id = msg.id, ts = msg.ts, role = msg.role,
                        content = msg.content,
                        citationsJson = chatGson.toJson(msg.citations),
                    )
                )
            }.onFailure {
                android.util.Log.w("Vorv/Chat", "chat persist failed: ${it.message}")
            }
            // Step 6: every turn becomes a ledger row in the same minute. A
            // failure here is logged, never swallowed silently.
            try {
                recordLearning(msg, previousAssistant, previousUser)
                refreshLedgerCounts()
            } catch (t: Throwable) {
                android.util.Log.w("Vorv/Learn", "ledger write failed: ${t.message}", t)
            }
        }
    }

    /** Reads the counts back from the table, so the screen never guesses. */
    private suspend fun refreshLedgerCounts() {
        val stats = learningStore.stats()
        _state.update {
            it.copy(
                ledgerRows = stats.rows,
                ledgerExamples = stats.examples,
                ledgerValRows = stats.valRows,
            )
        }
    }

    /**
     * Step 7 — write the corpus to a file the owner can send to the trainer,
     * then show what happened. An empty ledger produces no file and a sentence
     * that says why, never a green button over nothing.
     */
    fun saveTrainingFile() {
        viewModelScope.launch(Dispatchers.IO) {
            val rows = try {
                learningStore.rows()
            } catch (t: Throwable) {
                _state.update { it.copy(exportNote = "Could not read the learning table: ${t.message}") }
                return@launch
            }
            val jsonl = host.vorv.learn.LearningLedger.exportJsonl(rows)
            if (jsonl.isBlank()) {
                _state.update {
                    it.copy(exportNote = "Nothing to export yet: no answerable rows in the ledger. Talk to Vorv first.")
                }
                return@launch
            }
            // A-272: the sentence must count what is in the file, not what is
            // in the table — tool calls and blank turns never become lines.
            val result = host.vorv.learn.CorpusExport.write(appContext, jsonl, host.vorv.learn.LearningLedger.exportCount(rows))
            _state.update { it.copy(exportNote = result.message) }
            val file = result.file
            if (result.ok && file != null) {
                val intent = host.vorv.learn.CorpusExport.shareIntent(appContext, file)
                if (intent != null) {
                    try {
                        appContext.startActivity(intent)
                    } catch (t: Throwable) {
                        android.util.Log.w("Vorv/Learn", "share sheet failed: ${t.message}", t)
                    }
                }
            }
        }
    }

    private suspend fun recordLearning(
        msg: ChatMessage,
        previousAssistant: String?,
        previousUser: String? = null,
    ) {
        // A-268: a transcript entry (busy echo, canned hint, boot note) is shown
        // and persisted, but it is not a turn — it must not pair with anything.
        // #176: an assistant turn carries the prompt it answered, so it is
        // paired with that prompt, not with whatever was written last.
        val pair = host.vorv.learn.LearningLedger.pairFor(
            role = msg.role,
            content = msg.content,
            learnable = msg.learnable,
            promptText = msg.replyTo,
            lastAssistantText = previousAssistant,
            lastUserText = previousUser,
        ) ?: return
        learningStore.record(
            host.vorv.learn.LearningLedger.Row(
                ts = msg.ts,
                kind = pair.kind,
                sessionId = "chat",
                inputText = pair.input,
                outputText = pair.output,
                engineLabel = "",
            )
        )
    }

    /**
     * The kernel's tool result, written down while it is still true.
     *
     * This is the wire the review asked for. Before it, the ledger held only
     * chat and corrections, so the trainer could never see a build fail or a
     * build succeed — every build taught it nothing. A ledger write must never
     * interrupt a task, so a failure is logged; cancellation still propagates.
     */
    /** Writes the running task's checkpoint after a completed tool call. */
    private suspend fun checkpointToolStep(step: TraceStep.ToolEnd, input: String?) {
        val current = activeTaskState ?: return
        if (current.status != host.vorv.kernel.TaskState.RUNNING) return
        val now = System.currentTimeMillis()
        val next = current.withStep(
            host.vorv.kernel.TaskState.Step(
                iteration = step.iteration,
                tool = step.tool,
                ok = step.result.ok,
                output = host.vorv.kernel.TaskState.bounded(step.result.output),
                stderr = host.vorv.kernel.TaskState.bounded(step.result.stderr),
                error = step.result.error,
                durationMs = step.result.durationMs,
                ts = now,
                input = input?.let {
                    host.vorv.kernel.TaskState.bounded(it, host.vorv.kernel.TaskState.MAX_INPUT_CHARS)
                },
            ),
            now,
        )
        activeTaskState = next
        kotlinx.coroutines.withContext(Dispatchers.IO) {
            runCatching { taskStateStore.checkpoint(next, now) }
        }
    }

    private suspend fun recordToolOutcome(step: TraceStep.ToolEnd) {
        try {
            learningStore.record(
                host.vorv.learn.LearningLedger.toolRow(
                    ts = System.currentTimeMillis(),
                    tool = step.tool,
                    ok = step.result.ok,
                    output = step.result.output,
                    stderr = step.result.stderr,
                    error = step.result.error,
                )
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("Vorv/Learn", "tool outcome not recorded: ${e.message}")
        }
    }

    // M3 (code review, 2026-11): the exact bridge lambda THIS ViewModel
    // installed. Kept so onCleared() can clear the singleton reference
    // ONLY when it still points into this instance — never nulling a
    // newer ViewModel's sink in a recreation race.
    private val installedAuditSink: suspend (String, String, String) -> Unit =
        { kind, summary, detailsJson ->
            runCatching { db.episodeDao().insert(Episode(kind = kind, summary = summary, detailsJson = detailsJson)) }
        }

    init {
        // Slice 3: a job that a kill interrupted resumes by itself. The job
        // state is on disk with every finished step marked, so the resumed job
        // starts at the first unfinished step and never starts over. A job that
        // stopped to ask him a question is not restarted here.
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val waiting = host.vorv.appbuild.JobStore
                    .unfinished(host.vorv.appbuild.AppJob.projectsRoot(appContext))
                    .firstOrNull()
                if (waiting != null && !_state.value.busy) startAppJob(waiting.second.sentence)
            } catch (t: Throwable) {
                android.util.Log.w("Vorv/AppJob", "resume at start failed: ${t.message}", t)
            }
        }
        // The search page is a normal setting, not a secret: publish it so
        // Settings shows the saved address and never a stale field.
        viewModelScope.launch {
            prefs.searchPageUrl.collect { url ->
                _state.update { it.copy(searchPageUrl = url) }
            }
        }
        // Step 7: the Brain numbers are read from the table at boot, not
        // carried over from a previous process's opinion.
        viewModelScope.launch(Dispatchers.IO) {
            try {
                refreshLedgerCounts()
            } catch (t: Throwable) {
                android.util.Log.w("Vorv/Learn", "ledger read failed at boot: ${t.message}", t)
            }
        }
        refreshLinuxStatus()

        // 0.9.60: repair memory written by older builds — retire stored
        // questions and mirror active facts that are missing from the
        // knowledge web. Idempotent; a failure never blocks the app (the
        // prompt's read-time filters still protect it).
        viewModelScope.launch(Dispatchers.IO) {
            repairKnowledgeWebOnce()
        }

        // 0.9.18 — Brain health survives a restart, and every fact a brain
        // publishes re-renders the header through the ONE resolution.
        // H-4: the record lives in noBackupFilesDir, so it survives a restart
        // but never enters a cloud backup or a device-to-device transfer.
        viewModelScope.launch(Dispatchers.IO) {
            val store = host.vorv.llm.BrainFactsStore(appContext)
            runCatching { store.migrateLegacy(prefs) }
                .onFailure { android.util.Log.w("VorvBrainFacts", "legacy brain-facts migration failed: ${it.message}") }
            host.vorv.llm.BrainState.attachStore(save = store::save, load = store::load)
            // Upgrade the old small NVIDIA default that older builds saved
            // automatically. Its stale test/request history belonged to a
            // different model, so do not let it close the gate for the big
            // free NVIDIA model.
            val savedPid = prefs.cloudProviderId.first().let(::normalizeProviderId)
            val savedCloudModel = prefs.cloudCustomModel.first().trim()
            if (savedPid == "nvidia" &&
                savedCloudModel == host.vorv.llm.provider.ProviderRegistry.NVIDIA_LEGACY_SMALL_MODEL
            ) {
                prefs.setCloudCustomModel(host.vorv.llm.provider.ProviderRegistry.NVIDIA_BIG_MODEL)
                host.vorv.llm.BrainState.forgetFailures()
            }
        }
        viewModelScope.launch {
            host.vorv.llm.BrainState.facts.collect {
                _state.update { s -> refresh(s) }
            }
        }

        // v0.6.15: the session-grant audit channel — every command executed
        // under "Allow all shell commands this session" lands in the episode
        // log with its COMPLETE text. The grant replaces the per-command
        // dialog, never the record of what ran. Boot state starts clean: a
        // grant is a live user choice, not something a previous process
        // decided for this one.
        @Suppress("LeakingThis")
        SessionGrants.auditSink = installedAuditSink

        modelRepository.onTelemetry = { tps, ms ->
            viewModelScope.launch { kernel.emitTelemetry(tps.toFloat(), ms.toLong(), "local") }
        }

        // 0.9.48: the Brain screen follows the run row as the worker writes
        // progress, so a live run visibly moves even before the owner taps
        // Refresh.
        viewModelScope.launch(Dispatchers.IO) {
            host.vorv.tools.Attempt.of("observe training runs for the Brain screen") {
                db.trainingRunDao().observeRecent(30).collect { reloadBrain() }
            }
        }

        viewModelScope.launch {
            db.knowledgeDao().observeRecent(100).collect { entries ->
                _state.update { it.copy(memoryCount = entries.size) }
            }
        }
        viewModelScope.launch {
            db.skillDao().observeAll().collect { skills ->
                _state.update { it.copy(skills = skills, skillCount = skills.size) }
            }
        }
        _state.update { it.copy(toolCount = tools.size) }
        viewModelScope.launch {
            db.taskDao().observeRecent(50).collect { tasks ->
                _state.update { it.copy(recentTasks = tasks) }
            }
        }
        viewModelScope.launch {
            db.episodeDao().observeRecent(50).collect { episodes ->
                _state.update { it.copy(episodes = episodes) }
            }
        }
        viewModelScope.launch {
            // 0.9.18 — "has a key" means the SELECTED provider has one. The
            // old collector watched one single slot, so choosing another
            // provider reported "no key" while its key sat in the same file.
            secrets.keys.collect {
                val id = _state.value.providerId.let(::normalizeProviderId)
                _state.update { st ->
                    refresh(
                        st.copy(
                            hasApiKey = providerUsableWithoutKey(id) || secrets.keyFor(id).isNotBlank(),
                            hasGitHubToken = secrets.keyFor(host.vorv.selfupdate.SelfUpdate.KEY_ID).isNotBlank(),
                        ),
                    )
                }
            }
        }
        viewModelScope.launch {
            secrets.readError.collect { err ->
                _state.update { st -> refresh(st.copy(keyReadError = err)) }
            }
        }
        viewModelScope.launch {
            prefs.cloudProviderId.collect { id ->
                // A provider id that no longer exists must land on the default,
                // not keep an orphan key that would be sent to a different
                // vendor's address.
                val real = if (host.vorv.llm.provider.ProviderRegistry.byId(id) == null) {
                    host.vorv.llm.provider.ProviderRegistry.DEFAULT_ID
                } else id
                _state.update { st ->
                    refresh(
                        st.copy(
                            providerId = real,
                            hasApiKey = providerUsableWithoutKey(real) || secrets.keyFor(real).isNotBlank(),
                        ),
                    )
                }
            }
        }
        viewModelScope.launch {
            prefs.workspaceUri.collect { uri ->
                _state.update { it.copy(workspaceUri = uri) }
            }
        }
        viewModelScope.launch {
            prefs.llmMode.collect { mode ->
                val id = prefs.localModelId.first()
                val choice = ModelChoice.fromId(id)
                val ready = ModelManager.isDownloaded(choice)
                val bytes = if (ready) ModelManager.bytesOnDisk(choice) else 0L
                _state.update { prev ->
                    val next = prev.copy(llmMode = mode, localModelReady = ready, localBytesOnDisk = bytes)
                    refresh(next, choice)
                }
            }
        }
        viewModelScope.launch {
            prefs.cloudBaseUrl.collect { url ->
                _state.update { prev ->
                    val next = prev.copy(cloudBaseUrl = url)
                    refresh(next)
                }
            }
        }
        viewModelScope.launch {
            prefs.cloudCustomModel.collect { name ->
                _state.update { prev ->
                    val next = prev.copy(cloudCustomModel = name)
                    refresh(next)
                }
            }
        }
        viewModelScope.launch {
            prefs.autoFallback.collect { enabled ->
                _state.update { prev ->
                    val next = prev.copy(autoFallback = enabled)
                    refresh(next)
                }
            }
        }
        viewModelScope.launch {
            // docs/RULES.md: notes found by meaning. On by default.
            prefs.meaningRecall.collect { enabled ->
                _state.update { it.copy(meaningRecall = enabled) }
            }
        }
        viewModelScope.launch {
            // docs/RULES.md: a message when a task ends. On by default.
            prefs.finishNotify.collect { enabled ->
                _state.update { it.copy(finishNotify = enabled) }
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            // M1 (code review, 2026-11): chat history is PERSISTENT. Reload
            // the conversation on startup — a restart used to lose every
            // message while tool-call logs survived. Guarded with
            // messages.isEmpty() so a fast in-flight send never gets
            // overwritten by the (older) disk snapshot.
            val saved = runCatching { db.chatMessageDao().loadRecent() }.getOrDefault(emptyList())
            if (saved.isNotEmpty()) {
                val restored = saved.map { e ->
                    ChatMessage(
                        id = e.id,
                        role = e.role,
                        content = e.content,
                        citations = runCatching {
                            chatGson.fromJson<List<host.vorv.tools.Citation>>(
                                e.citationsJson,
                                object : com.google.gson.reflect.TypeToken<List<host.vorv.tools.Citation>>() {}.type,
                            )
                        }.getOrNull() ?: emptyList(),
                        ts = e.ts,
                    )
                }
                _state.update { s -> if (s.messages.isEmpty()) s.copy(messages = restored) else s }
            }
            // Order 9: a saved finished job corrects old failed rows and old
            // cards that still said "Built: not yet". Nothing is guessed: the
            // saved job state and the APK on disk provide every line.
            try {
                reconcileFinishedAppJobs()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (t: Throwable) {
                android.util.Log.w("Vorv/AppJob", "finished job reconcile failed: ${t.message}")
            }
            // A checkpoint left in "running" belongs to a process that died.
            // Move it to the interrupted slot and say so in the chat; a
            // continuation prompt carries it (TaskStatePrompt) until the
            // resumed task succeeds.
            // 0.9.48: a task row left IN_PROGRESS by a process that died is not
            // running in this process. Fail it with a readable reason instead
            // of leaving it looking active forever.
            host.vorv.tools.Attempt.of("mark stale in-progress tasks failed at boot") {
                db.taskDao().failRunningBefore(
                    bootStartedAt,
                    "Vorv stopped before this task finished; it is not running now.",
                )
            }
            val interrupted = runCatching { taskStateStore.markBootInterrupted() }.getOrNull()
            if (interrupted != null) {
                val notice = ChatMessage(
                    role = "assistant",
                    content = "I was interrupted while working on \"${interrupted.prompt.take(160)}\". " +
                        "${interrupted.steps.size} completed tool step(s) are saved. " +
                        "Say \"continue\" and I will pick up from the checkpoint.",
                    learnable = false,
                )
                _state.update { it.copy(messages = it.messages + notice) }
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            // One-shot cleanup of orphaned files from prior versions. Safe to
            // call every boot — only deletes files matching the LEGACY list.
            ModelManager.cleanupLegacyModelsDir(appContext)
            // Owner decision (2026-11): the Qwen 7B/3B weights are deleted from
            // devices that still hold them, before anything can pull again.
            ModelManager.cleanupRemovedModels(appContext)
            // A prefs value from an older build ("qwen7b"/"qwen3b") is not a
            // model this build has; normalise it once instead of carrying aliases.
            val stored = prefs.localModelId.first()
            if (ModelChoice.entries.none { it.id == stored }) {
                prefs.setLocalModelId(ModelChoice.OMNICODER9B.id)
            }
            val downloaded = mutableListOf<ModelChoice>()
            for (m in ModelChoice.entries) {
                if (ModelManager.isDownloaded(m)) downloaded.add(m)
            }
            _state.update { it.copy(downloadedModelIds = downloaded.map { m -> m.id }.toSet()) }
        }
        viewModelScope.launch {
            prefs.localModelId.collect { id ->
                val choice = ModelChoice.fromId(id)
                // Engine lifecycle is owned by ModelRepository (audit H-4) —
                // it serializes swaps behind a mutex and refuses to swap mid-task.
                val ready = ModelManager.isDownloaded(choice)
                val bytes = if (ready) ModelManager.bytesOnDisk(choice) else 0L
                _state.update { prev ->
                    val next = prev.copy(selectedModelId = id, localModelReady = ready, localBytesOnDisk = bytes)
                    refresh(next, choice)
                }
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            db.episodeDao().insert(Episode(kind = "boot", summary = "Vorv booted — ${tools.size} tools ready"))
            bootstrapSkills()
            runMaintenance()
        }
        viewModelScope.launch {
            kernel.trace.collect { step ->
                if (step is TraceStep.Streaming) {
                    _state.update { s ->
                        s.copy(liveStream = if (step.reset) "" else s.liveStream + step.delta)
                    }
                } else {
                    _state.update {
                        val clearStream = step is TraceStep.Thinking ||
                            step is TraceStep.ToolStart ||
                            step is TraceStep.Answer ||
                            step is TraceStep.Error ||
                            step is TraceStep.Done
                        it.copy(
                            liveTrace = it.liveTrace + step,
                            liveStream = if (clearStream) "" else it.liveStream,
                        )
                    }
                    // Every tool call becomes a ledger row — including the ones
                    // that failed. Without this the trainer only ever saw chat, so
                    // Vorv could learn how it talks and never how it builds.
                    if (step is TraceStep.ToolStart) {
                        pendingToolInput = step.input.toString()
                    }
                    if (step is TraceStep.ToolEnd) {
                        val input = pendingToolInput
                        pendingToolInput = null
                        recordToolOutcome(step)
                        checkpointToolStep(step, input)
                    }
                    if (step is TraceStep.Progress) reportProgress(step)
                }
            }
        }
    }

    /**
     * The owner's rule: a long task must say what the work is costing. The
     * kernel emits measured numbers; this turns them into one plain chat line
     * so the cost is visible without opening the Tasks tab.
     */
    private fun reportProgress(step: TraceStep.Progress) {
        val minutes = step.elapsedMs / 60_000
        val seconds = (step.elapsedMs / 1000) % 60
        val msg = ChatMessage(
            role = "assistant",
            content = "Still working — ${step.rounds} rounds done, ${step.requests} requests used, " +
                "${step.toolCalls} tool calls, $minutes min $seconds s so far.",
            learnable = false,
        )
        _state.update { it.copy(messages = it.messages + msg) }
        persistChat(msg)
    }

    /** Per-tool skill rows, checked individually so upgrades add new tools (audit M-8). */
    private suspend fun bootstrapSkills() {
        tools.forEach { t ->
            if (db.skillDao().getByName(t.name) == null) {
                db.skillDao().upsert(Skill(name = t.name, domain = "tools"))
            }
        }
        // A-43: rows from builds without a level writer still say Lv 1.
        db.skillDao().repairLevels()
    }

    /**
     * Data retention (audit privacy section): episodes, completed tasks and
     * tool calls older than RETENTION_DAYS are pruned at boot. User-taught
     * knowledge is NEVER auto-deleted.
     */
    private suspend fun runMaintenance() {
        val cutoff = System.currentTimeMillis() - RETENTION_DAYS * 24L * 60 * 60 * 1000
        runCatching {
            db.episodeDao().deleteOlderThan(cutoff)
            db.taskDao().deleteCompletedBefore(cutoff)
            db.toolCallDao().deleteOlderThan(cutoff)
        }
    }

    // ---- Step 9: the Brain screen -------------------------------------------------

    /** Re-reads the brain from disk and the run log from the database. */
    fun refreshBrain() {
        viewModelScope.launch(Dispatchers.IO) { reloadBrain() }
    }

    /**
     * 0.9.48: a "running" row whose worker is gone is not a live run. Refresh
     * used to re-read that same row and show no change, and brainBusy stayed
     * true from it. Repair it to a failed row with an honest sentence before
     * rendering, so Refresh always reflects reality.
     */
    private suspend fun reloadBrain() {
        val view = try {
            val dao = db.trainingRunDao()
            var rows = dao.recent(30)
            var repaired = false
            val now = System.currentTimeMillis()
            for (row in rows) {
                // 0.9.51: a row inserted a moment ago is not stale. The worker
                // inserts "running" and only then registers its id, so the old
                // check could mark a live run failed in that window. Fifteen
                // seconds is far longer than the insert-to-register gap and
                // far shorter than a real run.
                val young = now - row.startedAt < 15_000L
                if (row.state == "running" && !young && !host.vorv.learn.TrainingWorker.isActive(row.id)) {
                    dao.finish(
                        id = row.id,
                        state = "failed",
                        finishedAt = now,
                        generation = row.generation,
                        steps = row.steps,
                        trainLoss = row.trainLoss,
                        valLoss = row.valLoss,
                        seconds = row.seconds,
                        message = "Training stopped before this run finished: no worker is running it now. " +
                            "Nothing was saved; start a new run.",
                        decision = "",
                        corpusRows = row.corpusRows,
                    )
                    repaired = true
                }
            }
            if (repaired) rows = dao.recent(30)
            val runs = rows.map {
                host.vorv.learn.BrainReport.Run(
                    id = it.id, startedAt = it.startedAt, state = it.state,
                    generation = it.generation, rung = it.rung, corpusRows = it.corpusRows,
                    trainLoss = it.trainLoss, valLoss = it.valLoss, seconds = it.seconds,
                    message = it.message,
                )
            }
            host.vorv.tools.Attempt.of("refresh ledger counts on Brain refresh") { refreshLedgerCounts() }
            host.vorv.learn.BrainReport.build(host.vorv.learn.BrainPaths.dir(appContext), runs)
        } catch (t: Throwable) {
            // A-88: a read failure has its own banner. Writing it into
            // brainNote mixed it with live notes and nothing could clear it
            // without also erasing things like "Training started…".
            _state.update { it.brainReadFailed("Could not read the brain: ${t.javaClass.simpleName}: ${t.message}") }
            return
        }
        _state.update {
            it.copy(
                brain = view,
                // 0.9.51: a running row is shown as running. Stale rows were
                // repaired above, so this no longer keeps a dead run alive.
                brainBusy = view.runs.any { r -> r.state == "running" },
            ).brainReadSucceeded()
        }
    }

    /** The owner's own run: allowed on battery, it starts now; nothing waits for a charger. */
    fun trainNow(steps: Int = host.vorv.learn.TrainingWorker.DEFAULT_STEPS) {
        viewModelScope.launch {
            val rows = try {
                learningStore.count()
            } catch (t: Throwable) {
                android.util.Log.w("Vorv/Learn", "ledger count failed: ${t.message}", t)
                -1
            }
            if (rows == 0) {
                _state.update {
                    it.copy(brainNote = "Nothing to learn from yet: the ledger is empty. Talk to Vorv first.")
                }
                return@launch
            }
            if (rows < 0) {
                _state.update { it.copy(brainNote = "Could not read the learning table, so no training was started.") }
                return@launch
            }
            _state.update {
                it.copy(
                    brainBusy = true,
                    brainNote = "Training started on $rows ledger rows. It starts now and is allowed on battery; " +
                        "it keeps going if you leave the app.",
                )
            }
            try {
                host.vorv.learn.TrainingWorker.enqueue(appContext, steps = steps)
                // 0.9.51: show the new run row now, not after a manual Refresh.
                refreshBrain()
            } catch (t: Throwable) {
                // The state flag must not stay true when the work could not be
                // queued; say what happened instead of showing a fake start.
                _state.update {
                    it.copy(
                        brainBusy = false,
                        brainNote = "Could not start training: ${t.message ?: t.javaClass.simpleName}",
                    )
                }
            }
        }
    }

    /** One tap back to the previous accepted generation. */
    fun rollbackBrain() {
        viewModelScope.launch(Dispatchers.IO) {
            val root = try {
                host.vorv.learn.BrainPaths.dir(appContext)
            } catch (t: Throwable) {
                _state.update { it.copy(brainNote = "Could not open the brain folder: ${t.message}") }
                return@launch
            }
            val result = host.vorv.learn.GenerationStore(root).rollback()
            var note = when (result) {
                is host.vorv.learn.GenerationStore.Result.Ok -> result.message
                is host.vorv.learn.GenerationStore.Result.Refused -> result.message
            }
            if (result is host.vorv.learn.GenerationStore.Result.Ok) {
                result.generation?.let { gen ->
                    // The generation store already moved its pointer; this
                    // mirrors it for the weights reader and a failure is shown.
                    try {
                        host.vorv.learn.WeightsStore.setActive(root, gen.id)
                    } catch (t: Throwable) {
                        note += " The weights pointer could not be updated: ${t.message}"
                    }
                }
            }
            _state.update { it.copy(brainNote = note) }
            refreshBrain()
        }
    }

    /**
     * Step 10: the owner picks the zip a GPU run produced. The phone copies it,
     * unwraps it, hashes the model, grades it with its own suite and records the
     * result — accepted or refused, in words. Nothing here trusts the file.
     */
    fun importBrainZip(uri: android.net.Uri) {
        // A-270: an import is its own operation. The training flag is
        // recomputed from the run log by refreshBrain(), so a trip to the
        // Brain tab used to clear it and let a second import run.
        if (_state.value.brainImporting) return
        viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(brainImporting = true, brainNote = "Copying the GPU bundle…") }
            val root = try {
                host.vorv.learn.BrainPaths.dir(appContext)
            } catch (t: Throwable) {
                _state.update { it.copy(brainImporting = false, brainNote = "Could not open the brain folder: ${t.message}") }
                return@launch
            }
            val copy = java.io.File(appContext.cacheDir, "gpu-bundle-${System.currentTimeMillis()}.zip")
            try {
                val input = appContext.contentResolver.openInputStream(uri)
                    ?: throw java.io.IOException("the file picker returned nothing for this file")
                input.use { from -> copy.outputStream().use { to -> from.copyTo(to) } }
            } catch (t: Throwable) {
                copy.delete()
                _state.update {
                    it.copy(
                        brainImporting = false,
                        brainNote = "The bundle could not be copied into the app: " +
                            "${t.javaClass.simpleName}: ${t.message}. Nothing was imported.",
                    )
                }
                return@launch
            }

            val champion = try {
                host.vorv.learn.GenerationStore(root).champion()?.let { gen ->
                    host.vorv.learn.Trainer(root).evalRecord(gen.id)
                        ?: host.vorv.learn.PromotionGate.Report(gen.id, emptyMap(), emptyMap(), gen.valLoss)
                }
            } catch (t: Throwable) {
                android.util.Log.w("Vorv/Learn", "could not read the champion's evaluation: ${t.message}", t)
                null
            }

            val result = try {
                host.vorv.learn.GpuIntake.import(copy, root, champion)
            } catch (t: Throwable) {
                android.util.Log.e("Vorv/Learn", "GPU import failed: ${t.message}", t)
                host.vorv.learn.GpuIntake.Result.Failed(
                    "The bundle was not imported: ${t.javaClass.simpleName}: ${t.message}"
                )
            }
            copy.delete()
            val note = when (result) {
                is host.vorv.learn.GpuIntake.Result.Done ->
                    "GPU generation ${result.outcome.generation}: ${result.outcome.message}"

                is host.vorv.learn.GpuIntake.Result.Failed -> result.message
            }
            _state.update { it.copy(brainImporting = false, brainNote = note) }
            refreshBrain()
        }
    }

    fun setScreen(screen: String) {
        _state.update { it.copy(screen = screen) }
        if (screen == "brain") refreshBrain()
    }

    /**
     * Saves the results page web_search opens. No key and no account: the
     * page is read in Vorv's own browser, and the query is added as `?q=`.
     */
    fun setSearchPageUrl(url: String) {
        val trimmed = url.trim()
        val withScheme = if ("://" in trimmed) trimmed else "https://$trimmed"
        if (trimmed.isBlank() || !(withScheme.startsWith("http://") || withScheme.startsWith("https://"))) {
            _state.update {
                it.copy(searchPageError = "The search page must start with http:// or https://.")
            }
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            prefs.setSearchPageUrl(withScheme)
            _state.update { it.copy(searchPageUrl = withScheme, searchPageError = null) }
        }
    }

    /**
     * v0.7.0: saving a key now VERIFIES it with a real round-trip against
     * the selected cloud model ([CloudLlm.probe]) before trusting it.
     */
    fun setApiKey(key: String) {
        viewModelScope.launch(Dispatchers.IO) {
            // One key, or a refusal that says what is wrong. The field is a
            // paste target: four keys on four lines used to be saved as-is, and
            // then every cloud call failed with OkHttp's "Unexpected char 0x0a
            // … in Authorization value" — a sentence that names no cause.
            val one = try {
                host.vorv.llm.provider.ApiKey.normalize(key)
            } catch (e: IllegalArgumentException) {
                _state.update { it.copy(keyTesting = false, keyTestResult = "✗ ${e.message}") }
                return@launch
            }
            if (one.isBlank()) {
                _state.update { it.copy(keyTesting = false, keyTestResult = "✗ No key was typed, so nothing was saved.") }
                return@launch
            }
            // B-1 (code review, 2026-11): publish key presence IMMEDIATELY.
            // The hot SecretsStore flow also carries this update now, but
            // send()'s engineAvailable gate reads AgentState.hasApiKey —
            // setting it here means a freshly saved key is usable on the
            // very next message, with no dependency on collector scheduling.
            // This one line is the difference between "paste a key, get told
            // to paste a key" (the four-year first-run loop) and a working
            // default cloud mode.
            _state.update { it.copy(hasApiKey = one.isNotBlank()) }
            _state.update { it.copy(keyTesting = true, keyTestResult = null) }
            // 0.9.30: no compiled-in model catalogue. A blank address means the
            // owner's default (BrainTarget), so a fresh key is tested against it.
            val target = host.vorv.llm.provider.BrainTarget.resolveFor(
                prefs.cloudBaseUrl.first(),
                prefs.cloudCustomModel.first(),
                _state.value.providerId,
            )
            val probe = CloudLlm.probe(one, target.baseUrl, target.modelId)
            if (probe.isSuccess) {
                _state.update {
                    it.copy(
                        keyTesting = false,
                        keyTestResult = "✓ ${target.modelId} replied “${(probe.getOrNull() ?: "").take(40)}” — key works. Cloud mode switched ON.",
                    )
                }
                prefs.setLlmMode("cloud")
            } else {
                val reason = probe.exceptionOrNull()?.message ?: "unknown error"
                _state.update { it.copy(keyTesting = false, keyTestResult = "✗ $reason") }
            }
        }
    }

    /**
     * 0.9.37 — the one-time GitHub key that lets Vorv push a change to its own
     * code (self_update). Stored in the same encrypted store as the model keys,
     * never logged and never shown back. A blank value is "nothing to save",
     * not an error: the field is a paste target and an empty Save tap is a slip.
     */
    fun setGitHubToken(token: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val one = try {
                host.vorv.llm.provider.ApiKey.normalize(token)
            } catch (e: IllegalArgumentException) {
                _state.update { it.copy(setupError = e.message) }
                return@launch
            }
            if (one.isBlank()) return@launch
            secrets.setProviderKey(host.vorv.selfupdate.SelfUpdate.KEY_ID, one)
            _state.update { it.copy(hasGitHubToken = true) }
        }
    }

    /**
     * 0.9.13 — point the cloud brain at any provider that speaks the same
     * request format. Both fields are saved together and a key, if present,
     * is proven with one real call before the header claims it works.
     */
    fun setCloudProvider(baseUrl: String, model: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val pid = prefs.cloudProviderId.first()
                .let(::normalizeProviderId)
            val normalizedModel = host.vorv.llm.provider.ProviderRegistry
                .normalizeSavedModel(pid, model)
            prefs.setCloudBaseUrl(baseUrl)
            prefs.setCloudCustomModel(normalizedModel)
            if (pid == "custom" || host.vorv.llm.provider.ProviderRegistry.byId(pid)?.baseUrl.isNullOrBlank()) {
                prefs.setCustomRoute(baseUrl, normalizedModel)
            }
            _state.update { s ->
                refresh(s.copy(cloudBaseUrl = baseUrl.trim(), cloudCustomModel = normalizedModel))
            }
            // A failure from the previous provider/model says nothing about
            // the route the owner just saved.
            host.vorv.llm.BrainState.forgetFailures()
            val key = secrets.keyFor(pid)
            // A blank name means the selected provider's own default (the
            // large Qwen3 Coder on OpenRouter); only a provider with none
            // left blank still needs the owner to name a model.
            val modelId = host.vorv.llm.provider.BrainTarget.modelFor(normalizedModel, pid)
            if (modelId.isBlank()) {
                _state.update {
                    it.copy(keyTestResult = "✓ Address saved. No model name yet — type one or tap Refresh list.")
                }
                return@launch
            }
            if (key.isBlank()) {
                _state.update {
                    it.copy(keyTestResult = "✓ Address and model saved. No key for ${providerLabel(pid)}, so nothing was tested.")
                }
                return@launch
            }
            _state.update { it.copy(keyTesting = true, keyTestResult = null) }
            val probe = CloudLlm.probeAnswerAt(
                key,
                host.vorv.llm.provider.BrainTarget.baseFor(baseUrl, pid),
                modelId,
            )
            router.recordProbe(pid, probe.exceptionOrNull())
            _state.update {
                it.copy(
                    keyTesting = false,
                    keyTestResult = probe.fold(
                        onSuccess = { p ->
                            "✓ ${answeredName(modelId, p.answeredModel)} replied “${p.text.take(40)}” — " +
                                "works with your key."
                        },
                        onFailure = { e -> "✗ $modelId: ${explainLlmFailure(e)}" },
                    ),
                )
            }
        }
    }

    /**
     * 0.9.18 — pick which provider the cloud brain talks to. A preset fills
     * its address AND its first suggested coder id: the previous provider's
     * model id does not exist here, so keeping it would only produce a 404.
     */
    fun selectProvider(id: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val currentId = prefs.cloudProviderId.first().let(::normalizeProviderId)
            // Remember the custom endpoint before a preset overwrites the
            // shared base-url fields, so switching back restores it.
            if (currentId == "custom" && id != "custom") {
                prefs.setCustomRoute(prefs.cloudBaseUrl.first(), prefs.cloudCustomModel.first())
            }
            // A 401 from the last provider says nothing about this one.
            host.vorv.llm.BrainState.forgetFailures()
            val p = host.vorv.llm.provider.ProviderRegistry.byId(id)
            val isCustom = id == "custom" || p == null || p.baseUrl.isBlank()
            // The previous provider's model id does not exist here, so it is
            // replaced (never kept) — another vendor's id is a 404.
            // #240: never save a removed suggestion as the next route.
            val nextBase = if (isCustom) prefs.customBaseUrl() else p!!.baseUrl
            val nextModel = if (isCustom) {
                prefs.customModel()
            } else {
                p!!.suggestions.firstOrNull {
                    !host.vorv.llm.provider.ProviderRegistry.isRemovedModelId(it)
                }.orEmpty()
            }
            prefs.setCloudBaseUrl(nextBase)
            prefs.setCloudCustomModel(nextModel)
            // Write the provider id LAST: its collector publishes the new
            // provider immediately, so the address/model must already match.
            prefs.setCloudProviderId(id)
            _state.update { s ->
                refresh(
                    s.copy(
                        providerId = id,
                        cloudBaseUrl = nextBase,
                        cloudCustomModel = nextModel,
                        // A result about the previous provider says nothing
                        // about this one; leaving it on screen was stale.
                        catalogIds = emptyList(),
                        catalogNote = null,
                        catalogLoading = false,
                        catalogError = null,
                        keyTestResult = null,
                        keyTesting = false,
                        hasApiKey = providerUsableWithoutKey(id) || secrets.keyFor(id).isNotBlank(),
                    ),
                )
            }
            // A provider with a saved key (or a real keyless door) gets a real
            // test — the header never claims a coder works because a name is on file.
            if (providerUsableWithoutKey(id) || secrets.keyFor(id).isNotBlank()) testProvider()
        }
    }

    /** Saves (encrypted) the key FOR THE SELECTED PROVIDER, then proves it. */
    fun saveProviderKey(key: String) {
        viewModelScope.launch(Dispatchers.IO) {
            // A-266: check the paste BEFORE storing it, and answer in ApiKey's
            // own words. normalize refuses two keys on two lines (or a value
            // with a space in the middle) by throwing; that throw used to
            // escape this coroutine and kill the process, and only after the
            // bad value had already been saved.
            val normalized = try {
                host.vorv.llm.provider.ApiKey.normalize(key)
            } catch (e: IllegalArgumentException) {
                _state.update { it.copy(keyTesting = false, keyTestResult = "✗ ${e.message}") }
                return@launch
            }
            val id = _state.value.providerId.let(::normalizeProviderId)
            secrets.setProviderKey(id, normalized)
            // A new key is a new fact: a refusal from the old one must not
            // keep this door out of the way.
            router.forgetKeyRefusal(id)
            _state.update { s ->
                refresh(s.copy(hasApiKey = normalized.isNotBlank(), keyTestResult = null))
            }
            _state.update { it.copy(keyTesting = true) }
            val target = host.vorv.llm.provider.BrainTarget.resolveFor(
                _state.value.cloudBaseUrl,
                _state.value.cloudCustomModel,
                id,
            )
            val base = target.baseUrl
            val model = target.modelId
            var probe = CloudLlm.probeAnswerAt(normalized, base, model)
            val provider = host.vorv.llm.provider.ProviderRegistry.byId(id)
                ?: host.vorv.llm.provider.ProviderRegistry.byIdOrCustom(id, base)
            router.recordProbe(id, probe.exceptionOrNull())
            var usedModel = model
            var switched: host.vorv.llm.provider.ModelRescue.Healed? = null
            if (probe.isFailure && host.vorv.llm.provider.ModelRescue.isModelFault(probe.exceptionOrNull())) {
                switched = rescueModel(normalized, base, model, provider)
                if (switched != null) {
                    usedModel = switched.model
                    prefs.setCloudCustomModel(switched.model)
                    probe = Result.success(CloudLlm.Probe(switched.reply, switched.model))
                    router.recordProbe(id, null)
                    _state.update { s -> refresh(s.copy(cloudCustomModel = switched.model)) }
                }
            }
            _state.update {
                it.copy(
                    keyTesting = false,
                    keyTestResult = probe.fold(
                        onSuccess = { p ->
                            if (switched != null) {
                                "✓ ${provider.label}: switched from $model to $usedModel — $model answered " +
                                    "HTTP 200 with no text. $usedModel replied “${p.text.take(40)}”."
                            } else {
                                "✓ ${provider.label} answered “${p.text.take(40)}” with " +
                                    "${answeredName(model, p.answeredModel)} — this coder works."
                            }
                        },
                        onFailure = { e -> "✗ ${provider.label} · $model: ${explainLlmFailure(e)}" },
                    ),
                )
            }
            _state.update { s -> refresh(s) }
        }
    }

    /** Asks the provider what it serves and shows it; a failure is shown, not swallowed. */
    fun refreshProviderModels() {
        viewModelScope.launch(Dispatchers.IO) {
            val s = _state.value
            val id = s.providerId.let(::normalizeProviderId)
            val provider = host.vorv.llm.provider.ProviderRegistry.byIdOrCustom(id, s.cloudBaseUrl)
            _state.update { it.copy(catalogLoading = true, catalogError = null) }
            val listing = catalog.fetch(provider, secrets.keyFor(id))
            // Free first: the owner never pays, so a priced id must never sit
            // at the top of the list he is choosing from.
            val usable = listing.entries
                .sortedByDescending { it.free }
                .map { e -> e.id }
                .filterNot { host.vorv.llm.provider.ProviderRegistry.isRemovedModelId(it) }
            val hidden = listing.entries.size - usable.size
            _state.update {
                it.copy(
                    catalogLoading = false,
                    catalogIds = usable,
                    catalogNote = if (hidden > 0) {
                        "$hidden model${if (hidden == 1) "" else "s"} hidden - you asked for " +
                            "${if (hidden == 1) "it" else "them"} gone."
                    } else null,
                    catalogError = listing.error?.let { err ->
                        "Could not read the model list: $err. You can still type a model name."
                    },
                )
            }
        }
    }

    /** Runs the probe for whatever is selected now (Setup → Test this coder). */
    fun testProvider() {
        viewModelScope.launch(Dispatchers.IO) {
            val s = _state.value
            val id = s.providerId.let(::normalizeProviderId)
            val key = secrets.keyFor(id)
            val keyless = providerUsableWithoutKey(id)
            if (key.isBlank() && !keyless) {
                _state.update {
                    it.copy(keyTestResult = "✗ No key saved for ${providerLabel(id)} — paste one and tap Save & Test.")
                }
                return@launch
            }
            _state.update { it.copy(keyTesting = true, keyTestResult = null) }
            val target = host.vorv.llm.provider.BrainTarget.resolveFor(s.cloudBaseUrl, s.cloudCustomModel, id)
            val base = target.baseUrl
            val model = target.modelId
            val provider = host.vorv.llm.provider.ProviderRegistry.byId(id)
                ?: host.vorv.llm.provider.ProviderRegistry.byIdOrCustom(id, s.cloudBaseUrl)
            var probe = CloudLlm.probeAnswerAt(key, base, model, provider)
            router.recordProbe(id, probe.exceptionOrNull())
            var usedModel = model
            var switched: host.vorv.llm.provider.ModelRescue.Healed? = null
            // An empty answer from one model is not a verdict on the key: ask
            // the provider what it serves and prove the next coder instead of
            // leaving a red line for the owner to clear by hand.
            if (probe.isFailure && host.vorv.llm.provider.ModelRescue.isModelFault(probe.exceptionOrNull())) {
                switched = rescueModel(key, base, model, provider)
                if (switched != null) {
                    usedModel = switched.model
                    prefs.setCloudCustomModel(switched.model)
                    _state.update { st -> refresh(st.copy(cloudCustomModel = switched.model)) }
                    probe = Result.success(CloudLlm.Probe(switched.reply, switched.model))
                }
            }
            _state.update {
                it.copy(
                    keyTesting = false,
                    keyTestResult = probe.fold(
                        onSuccess = { p ->
                            if (switched != null) {
                                "✓ switched from $model to $usedModel — $model answered HTTP 200 with no text. " +
                                    "$usedModel replied “${p.text.take(40)}” with your key, and is saved as the coder."
                            } else {
                                "✓ ${answeredName(model, p.answeredModel)} replied “${p.text.take(40)}” — " +
                                    "works with your key."
                            }
                        },
                        onFailure = { e -> "✗ $model: ${explainLlmFailure(e)}" },
                    ),
                )
            }
            _state.update { st -> refresh(st) }
        }
    }

    /** Tries the models the provider lists until one answers; null means none did. */
    private suspend fun rescueModel(
        key: String,
        base: String,
        model: String,
        provider: host.vorv.llm.provider.Provider,
    ): host.vorv.llm.provider.ModelRescue.Healed? {
        val listing = catalog.cached(provider.id) ?: catalog.fetch(provider, key)
        if (listing.error != null) return null
        return host.vorv.llm.provider.ModelRescue.heal(model, listing.entries) { id ->
            CloudLlm.probeAt(key, base, id, provider)
        }
    }

    private fun providerLabel(id: String): String =
        host.vorv.llm.provider.ProviderRegistry.byId(id)?.label ?: id

    /** True only for a real door that needs no key (Kilo's anonymous free door). */
    private fun providerUsableWithoutKey(id: String): Boolean =
        host.vorv.llm.provider.ProviderRegistry.byId(id)?.needsKey == false

    /**
     * The name a result shows. A router alias chose a different model, so name
     * both: the alias the owner asked and the model that answered.
     */
    private fun answeredName(requested: String, answered: String): String =
        if (answered.isBlank() || answered == requested) requested else "$requested → $answered"

    /**
     * Gate 0 — the chosen provider first, then every other provider this owner
     * holds a key for. One refused key or one outage is then a detour, not a
     * dead end, and nothing is invented: a provider with no stored key is left
     * out of the chain.
     */
    private suspend fun providerFallbacks(
        baseUrl: String,
        customModel: String,
    ): List<host.vorv.llm.provider.ProviderChainLlm.Route> {
        val routes = host.vorv.tools.Attempt.of("list the providers this owner holds keys for") {
            val pid = prefs.cloudProviderId.first()
                .let(::normalizeProviderId)
            host.vorv.llm.provider.ProviderPool.routesFor(
                providerId = pid,
                cloudBaseUrl = baseUrl,
                cloudCustomModel = customModel,
                keys = secrets.keys.value,
                includeKeyless = true,
            )
        }
        return routes ?: emptyList()
    }

    /**
     * A provider swap is never silent: the episode log keeps the reason, and
     * the header stops claiming the chosen provider answered.
     */
    private fun recordProviderFailover(answeredBy: String, reason: String) {
        val label = failoverNotice(answeredBy)
        _state.update {
            // The Setup line is rebuilt here too: a switch must show on the
            // line the owner reads, not only in the chat header.
            val next = it.copy(currentLlmLabel = label, failoverLabel = label)
            next.copy(cloudStatus = cloudStatusFor(next))
        }
        viewModelScope.launch(Dispatchers.IO) {
            host.vorv.tools.Attempt.of("record in the episode log which provider answered") {
                db.episodeDao().insert(
                    Episode(
                        kind = "fallback",
                        summary = "Your provider did not answer — $answeredBy answered instead",
                        // #174: hand-built JSON with only quotes replaced is
                        // not JSON — a backslash, newline or control character
                        // in a provider's reason makes the episode unreadable.
                        detailsJson = com.google.gson.JsonObject().apply {
                            addProperty("answered_by", answeredBy)
                            addProperty("reason", reason.take(300))
                        }.toString(),
                    )
                )
            }
        }
    }

    /**
     * Turns an exception into the sentence an owner can act on. The old UI
     * printed the exception text, so "HTTP 401" and "retired model" looked
     * alike.
     */


    /** v0.7.0 — arm/disarm the cloud→offline fallback (cloud mode only). */
    fun setAutoFallback(enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) { prefs.setAutoFallback(enabled) }
    }

    /** docs/RULES.md: notes found by meaning (on) or by words only (off). */
    fun setMeaningRecall(enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) { prefs.setMeaningRecall(enabled) }
    }

    /** docs/RULES.md: a message when a task ends, even with the app closed. */
    fun setFinishNotify(enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) { prefs.setFinishNotify(enabled) }
    }

    // ------------------------------------------------ telling him a task ended
    //
    // docs/RULES.md: "it must reach him on his phone when a task finishes AND
    // when it is stuck and needs an answer from him, even if the app is
    // closed." The notice is posted from here, with no Activity involved, so
    // it works off-screen. When Android will not show it (permission, battery
    // saver) one line in the chat says so — the app never claims he was told.

    /** Posts the finish/failed notice, and says so plainly when it may not arrive. */
    private suspend fun tellHim(taskId: String, prompt: String, ok: Boolean, answer: String) {
        val line = answer.lineSequence().firstOrNull { it.isNotBlank() }?.trim()
            ?: if (ok) "Done." else "It stopped without a message."
        postNotice(
            host.vorv.service.FinishNotice(
                taskId = taskId,
                taskName = prompt,
                outcome = if (ok) host.vorv.service.FinishOutcome.FINISHED
                else host.vorv.service.FinishOutcome.FAILED,
                line = line,
            )
        )
    }

    /** A task that threw: the notice carries the reason, one line. */
    private suspend fun tellHimFailed(taskId: String, prompt: String, reason: String?) {
        postNotice(
            host.vorv.service.FinishNotice(
                taskId = taskId,
                taskName = prompt,
                outcome = host.vorv.service.FinishOutcome.FAILED,
                line = "It stopped: ${reason ?: "no reason given"}",
            )
        )
    }

    /** A task is waiting for his answer, so the notice says it needs him. */
    private suspend fun tellHimNeedsYou(taskId: String, prompt: String, question: String) {
        val first = question.lineSequence().firstOrNull { it.isNotBlank() }?.trim() ?: question
        postNotice(
            host.vorv.service.FinishNotice(
                taskId = taskId,
                taskName = prompt,
                outcome = host.vorv.service.FinishOutcome.NEEDS_YOU,
                line = first,
            )
        )
    }

    private suspend fun postNotice(notice: host.vorv.service.FinishNotice) {
        val enabled = finishNotifyOn()
        val result = host.vorv.service.FinishNotifier.post(
            appContext, notice, enabled, host.vorv.service.AppVisibility.visible,
        )
        when (result) {
            host.vorv.service.PostResult.MAY_BE_HELD -> noteToHim(
                "Battery saver is on, so Android may pause Vorv while the phone is " +
                    "asleep. I posted the message, but if it is late, the result is " +
                    "here in the chat."
            )
            host.vorv.service.PostResult.NOT_ALLOWED -> noteToHim(
                "I could not tell you with a notification: Android has not allowed Vorv " +
                    "to send notifications. This result is here in the chat."
            )
            host.vorv.service.PostResult.FAILED -> noteToHim(
                "I could not post the notification. This result is here in the chat."
            )
            else -> Unit
        }
    }

    /** One line from Vorv itself, not the model: no lesson is learnt from it. */
    private fun noteToHim(text: String) {
        val msg = ChatMessage(role = "assistant", content = text, learnable = false)
        _state.update { it.copy(messages = it.messages + msg) }
        persistChat(msg)
    }

    /** Ask the owner, and tell him first that he is needed — off-screen too. */
    private suspend fun needsHimThen(
        taskId: String,
        prompt: String,
        question: String,
        answer: suspend () -> host.vorv.agent.ConsentDecision,
    ): host.vorv.agent.ConsentDecision {
        tellHimNeedsYouQuietly(taskId, prompt, question)
        return answer()
    }

    private suspend fun needsHimThenAllowed(
        taskId: String,
        prompt: String,
        question: String,
        answer: suspend () -> Boolean,
    ): Boolean {
        tellHimNeedsYouQuietly(taskId, prompt, question)
        return answer()
    }

    /** The setting, or on when it cannot be read: a missed message is worse. */
    private suspend fun finishNotifyOn(): Boolean = try {
        prefs.finishNotify.first()
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        host.vorv.tools.Attempt.note("reading the finish-notify setting", e)
        true
    }

    /** A notice that cannot be posted must never stop the question being asked. */
    private suspend fun tellHimNeedsYouQuietly(taskId: String, prompt: String, question: String) {
        try {
            tellHimNeedsYou(taskId, prompt, question)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            host.vorv.tools.Attempt.note("telling him a task needs him", e)
        }
    }

    fun setLlmMode(mode: String) {
        viewModelScope.launch(Dispatchers.IO) { prefs.setLlmMode(mode) }
    }

    /**
     * Switch the active local model via ModelRepository — refuses while a
     * task is running and surfaces the honest reason in setupError.
     */
    fun setLocalModel(id: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val choice = ModelChoice.fromId(id)
            try {
                modelRepository.swapModel(choice)
                // #167: only a swap that happened may move the saved selection.
                // Saved first, a refusal (a task is running) left the preference
                // pointing at a model that was never loaded, and the next send
                // built from it.
                prefs.setLocalModelId(id)
                val ready = ModelManager.isDownloaded(choice)
                val bytes = if (ready) ModelManager.bytesOnDisk(choice) else 0L
                _state.update { prev ->
                    val next = prev.copy(
                        selectedModelId = id,
                        localModelReady = ready,
                        localBytesOnDisk = bytes,
                        setupError = null,
                    )
                    refresh(next, choice)
                }
            } catch (e: IllegalStateException) {
                // The refusal stands and the previous selection stays selected.
                _state.update { it.copy(setupError = e.message) }
            }
        }
    }

    fun setWorkspaceUri(uri: String) {
        viewModelScope.launch(Dispatchers.IO) { prefs.setWorkspaceUri(uri) }
    }

    /** One-time download of the selected local model, with real progress in state. */
    fun downloadLocalModel() {
        if (_state.value.downloadingModel || _state.value.busy) return
        val choice = ModelChoice.fromId(_state.value.selectedModelId)
        _state.update { it.copy(downloadingModel = true, downloadProgress = 0, setupError = null) }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                if (ModelManager.isDownloaded(choice)) {
                    _state.update { it.copy(downloadingModel = false, downloadProgress = 100) }
                    return@launch
                }
                ModelManager.pull(choice).collect { pct ->
                    _state.update { it.copy(downloadProgress = pct) }
                }
                // Engine creation is lazy now — activeEngine() builds it under
                // the repository lock on first use. No release/create race here.
                val newDownloaded = _state.value.downloadedModelIds + choice.id
                _state.update { prev ->
                    val next = prev.copy(
                        localModelReady = true,
                        localBytesOnDisk = ModelManager.bytesOnDisk(choice),
                        downloadingModel = false,
                        downloadedModelIds = newDownloaded,
                        setupError = null,
                    )
                    refresh(next, choice)
                }
                db.episodeDao().insert(Episode(kind = "lesson", summary = "Local model downloaded: ${choice.id} — NPU offline mode available"))
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        downloadingModel = false,
                        downloadProgress = 0,
                        setupError = "Download failed: ${e.message ?: "unknown error"}",
                    )
                }
                db.episodeDao().insert(Episode(kind = "error", summary = "Model download failed for ${choice.id}: ${e.message}"))
            }
        }
    }

    /** Clear the setup error after the user dismisses it. */
    fun clearSetupError() {
        _state.update { it.copy(setupError = null) }
    }

    fun deleteLocalModel(choice: ModelChoice) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                modelRepository.deleteModel(choice)
            } catch (e: IllegalStateException) {
                _state.update { it.copy(setupError = e.message) }
                return@launch
            }
            val activeId = _state.value.selectedModelId
            if (activeId == choice.id) {
                val newDownloaded = _state.value.downloadedModelIds - choice.id
                _state.update { prev ->
                    val next = prev.copy(
                        localModelReady = false,
                        localBytesOnDisk = 0L,
                        llmMode = "cloud",
                        downloadedModelIds = newDownloaded,
                    )
                    refresh(next, choice)
                }
                prefs.setLlmMode("cloud")
            } else {
                _state.update { it.copy(downloadedModelIds = it.downloadedModelIds - choice.id) }
            }
        }
    }

    // ------------------------------------------------------- consent bridge

    /**
     * Suspends until the user answers the confirmation dialog (or 60s elapses
     * = deny). One dialog at a time; a second request waits for the first.
     */
    private suspend fun requestConfirmation(message: String): Boolean = consent.request(message)

    fun respondConfirmation(id: String, allowed: Boolean) = consent.respond(id, allowed)

    /**
     * v0.6.15: the consent dialog's third answer — "Allow all this session".
     * Approves the CURRENT command like Allow, and additionally records the
     * user's session grant: subsequent shell commands skip the dialog but
     * are each audited (complete command → episode log) and counted. The
     * grant dies with the process and is revocable in Setup anytime. Only
     * ever reachable on a shell consent — the dialog only shows the button
     * when [PendingConfirmation.offerSessionGrant] is true.
     */
    fun respondConfirmationWithSessionGrant(id: String) {
        val pending = _state.value.pendingConfirmation ?: return
        if (pending.id != id || !pending.offerSessionGrant) return
        SessionGrants.grantShellForSession()
        viewModelScope.launch {
            runCatching {
                db.episodeDao().insert(Episode(
                    kind = "session_grant",
                    summary = "User granted all shell commands for this session",
                    detailsJson = "{}",
                ))
            }
        }
        respondConfirmation(id, true)
        refreshSessionGrants()
    }

    /** Setup → session grants → REVOKE: the next shell command asks again. */
    fun revokeShellSessionGrant() {
        SessionGrants.revokeShellGrant()
        viewModelScope.launch {
            runCatching {
                db.episodeDao().insert(Episode(
                    kind = "session_grant_revoked",
                    summary = "User revoked the shell session grant",
                    detailsJson = "{}",
                ))
            }
        }
        refreshSessionGrants()
    }

    /** Mirror the SessionGrants singleton into UI state (Setup card). */
    fun refreshSessionGrants() {
        _state.update {
            it.copy(
                shellVerifiedThisSession = SessionGrants.shellVerified,
                shellBlockedThisSession = SessionGrants.shellBlocked,
                shellSessionGrant = SessionGrants.shellAllCommands,
                shellAutoRunCount = SessionGrants.autoRunCount,
            )
        }
    }

    // ------------------------------------- Linux system setup (Setup tab)

    /**
     * Live status of Vorv's own computer. The read opens the APK, lists its
     * assets and stats the rootfs, so it runs on a worker thread and the
     * state is published when it lands (#172) — never inline in the
     * constructor on the main thread.
     */
    fun refreshLinuxStatus() {
        viewModelScope.launch {
            val status = host.vorv.linux.readLinuxBootStatus(linuxSystem)
            _state.update {
                it.copy(
                    linuxAvailable = status.available,
                    linuxTranslationBlocked = linuxSystem.translationBlocked(),
                    linuxPayloadInApk = status.payloadInApk,
                    linuxProvisioned = status.provisioned,
                    linuxDiagnostics = status.diagnostics,
                    toolchainInstalled = status.toolchainInstalled,
                    linuxRunning = linuxSystem.running,
                    linuxHome = linuxSystem.home.absolutePath,
                )
            }
        }
    }

    /** The loader proot was handed, shown with a failure so the cause is visible. */
    private fun loaderTail(guest: host.vorv.linux.LinuxSystem): String =
        "\n\nproot loader used: " + (guest.resolveLoader()?.absolutePath ?: "none executable") +
            "\nproot binary: " + (guest.prootExecutable()?.absolutePath ?: "missing")

    /** Setup → Linux system → TEST. Runs PROBE_COMMAND in the guest — nothing else. */
    fun testLinuxSystem() {
        if (_state.value.linuxTesting) return
        _state.update { it.copy(linuxTesting = true, linuxTestResult = null) }
        viewModelScope.launch(Dispatchers.IO) {
            val guest = linuxSystem
            var inspected: host.vorv.linux.LinuxPayload.State? = null
            if (!guest.isAvailable()) inspected = runCatching { guest.payloadReport() }.getOrNull()
            val verdict = if (!guest.isAvailable()) {
                when {
                    inspected == null || !inspected.payloadInApk ->
                        "NO LINUX SYSTEM IN THIS BUILD — this APK has no payload at all (tools/forge/fetch-linux.sh)."
                    else ->
                        "THE PAYLOAD IS IN THIS APK BUT ANDROID DID NOT UNPACK IT FOR THIS INSTALL.\n" +
                            "That unpack happens at install time, so the fix is a clean install, not a setting:\n" +
                            "  1. uninstall Vorv,  2. install the same APK again.\n\n" +
                            "Checked on this phone:\n" +
                            "  in the APK: " + (inspected.apkEntry ?: "no") + "\n" +
                            "  for ABI: " + (inspected.abi ?: "none") + "\n" +
                            "  found by the runtime: " + (inspected.resolvedPath ?: "no") + "\n" +
                            "  unpacked copy: " + (if (inspected.extracted) "present" else "missing") + "\n" +
                            "  assessment: " + (inspected.diagnosis ?: "the binaries look right, the guest refused to start")
                }
            } else {
                val shell = runCatching { guest.run(PROBE_COMMAND, 180_000, emptyList(), "/root") }
                    .getOrElse { host.vorv.linux.LinuxSystem.Shell(-1, "", it.message, true) }
                when {
                    shell.timedOut -> "FAILED — the guest did not answer within 180s. " +
                        (shell.error ?: "No output.") + loaderTail(guest)
                    shell.exitCode != 0 -> "FAILED — the guest answered with exit ${shell.exitCode}:\n" +
                        listOf(shell.output, shell.error.orEmpty())
                            .filter { it.isNotBlank() }
                            .joinToString("\n")
                            .takeLast(2_000) + loaderTail(guest)
                    else -> "ALL GOOD — a real command ran inside Vorv's Linux system:\n" +
                        shell.output.trim().takeLast(2_000)
                }
            }
            if (verdict.startsWith("ALL GOOD")) SessionGrants.markShellVerified()
            _state.update {
                it.copy(
                    linuxTesting = false,
                    linuxTestResult = verdict,
                    linuxAvailable = guest.isAvailable(),
                    linuxTranslationBlocked = guest.translationBlocked(),
                    linuxPayloadInApk = guest.inspectPayload().payloadInApk,
                    linuxProvisioned = guest.isProvisioned(),
                    linuxDiagnostics = guest.diagnose(),
                    shellVerifiedThisSession = SessionGrants.shellVerified,
                    shellBlockedThisSession = SessionGrants.shellBlocked,
                )
            }
        }
    }

    /**
     * Setup → Linux system → START. Unpacks it on first use, then runs one real
     * command. Nothing is claimed unless the guest answers.
     */
    fun startLinuxSystem() {
        if (_state.value.linuxStarting) return
        _state.update { it.copy(linuxStarting = true) }
        viewModelScope.launch(Dispatchers.IO) {
            val guest = linuxSystem
            val started = try {
                guest.start()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure<host.vorv.linux.LinuxSystem.Shell>(
                    IllegalStateException(e.message ?: e.javaClass.simpleName),
                )
            }
            val text = started.fold(
                onSuccess = { shell ->
                    "STARTED — a real command ran inside Vorv's Linux system:\n" +
                        shell.output.trim().takeLast(2_000)
                },
                onFailure = { e ->
                    "DID NOT START — " + (e.message ?: e.javaClass.simpleName) + loaderTail(guest)
                },
            )
            if (started.isSuccess) SessionGrants.markShellVerified()
            _state.update {
                it.copy(
                    linuxStarting = false,
                    linuxRunning = guest.running,
                    linuxHome = guest.home.absolutePath,
                    linuxProvisioned = guest.isProvisioned(),
                    linuxTestResult = text,
                    shellVerifiedThisSession = SessionGrants.shellVerified,
                    shellBlockedThisSession = SessionGrants.shellBlocked,
                )
            }
        }
    }

    /**
     * Setup → Linux system → STOP. Ends a running guest and marks it stopped.
     * Nothing is deleted; the next command starts it again.
     */
    fun stopLinuxSystem() {
        linuxSystem.stop()
        _state.update { it.copy(linuxRunning = false, linuxStarting = false) }
    }

    /** Setup → manual fallback: open Vorv's own Android settings page. */
    fun openAppSettings() {
        runCatching {
            appContext.startActivity(
                android.content.Intent(
                    android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    android.net.Uri.parse("package:${appContext.packageName}"),
                ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    // ------------------------------------------------------- send / tasks

    /**
     * v0.6.16: STOP — the user's exit from any running task. Cancels the
     * kernel loop at its next suspension point; the honest stopped-by-user
     * message comes from send()'s CancellationException handler. Safe to
     * call anytime (no-op when idle). The consent dialog, if one is up,
     // is cleared by requestConfirmation's own finally.
     */
    fun stopCurrentTask() {
        val job = currentTaskJob
        // 0.9.48: GenieX's native generation does not stop just because the
        // coroutine is cancelled; tell the local engine to stop now too.
        modelRepository.stopActiveGeneration()
        if (job == null) {
            if (_state.value.busy) {
                val msg = ChatMessage(
                    role = "assistant",
                    content = "Stop requested, but no running task was found. The task is not running now.",
                    learnable = false,
                )
                _state.update { it.copy(messages = it.messages + msg, busy = false, liveTrace = emptyList(), liveStream = "") }
                persistChat(msg)
            }
            // 0.9.51: a row left IN_PROGRESS by a task whose Job is gone is not
            // running. Mark it failed so the Tasks tab stops saying it is.
            viewModelScope.launch(Dispatchers.IO) {
                try {
                    db.taskDao().failRunningBefore(
                        System.currentTimeMillis() + 1,
                        "Stopped by you; no worker was running this task.",
                    )
                } catch (t: Throwable) {
                    host.vorv.tools.Attempt.note("mark stopped tasks failed", t)
                }
            }
            return
        }
        job.cancel(kotlinx.coroutines.CancellationException("stopped by user"))
        stopWatchdogTask?.cancel(false)
        stopWatchdogTask = stopWatchdogExecutor.schedule({
            if (!job.isCompleted) {
                val msg = ChatMessage(
                    role = "assistant",
                    content = "Stop requested, but the task did not stop within ${STOP_WATCHDOG_MS / 1000} s. " +
                        "It is still running. Tap STOP again or close Vorv.",
                    learnable = false,
                )
                _state.update { it.copy(messages = it.messages + msg) }
                persistChat(msg)
            }
        }, STOP_WATCHDOG_MS, TimeUnit.MILLISECONDS)
    }

    /**
     * Runs one app job from the owner's sentence. The job writes files, builds,
     * repairs and installs; this method only wires it and keeps a wake lock while
     * it runs. The lock is released in `finally`, whatever happens.
     */
    private fun startAppJob(sentence: String) {
        currentTaskJob = viewModelScope.launch(Dispatchers.IO) {
            val projectsRoot = host.vorv.appbuild.AppJob.projectsRoot(appContext)
            val resuming = host.vorv.appbuild.JobStore.allUnfinished(projectsRoot)
                .any { it.second.sentence == sentence }
            val staleCards = if (resuming) {
                // Read the saved chat too: at boot the auto-resume can start
                // before the transcript coroutine has restored state.messages.
                val fromDb = try {
                    db.chatMessageDao().loadRecent().map { e ->
                        ChatMessage(id = e.id, role = e.role, content = e.content, ts = e.ts)
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    emptyList()
                }
                val all = (_state.value.messages + fromDb).distinctBy { it.id }
                host.vorv.appbuild.AppResumeReconcile.staleCardsFor(all, sentence)
            } else {
                emptyList()
            }
            _state.update {
                it.copy(
                    busy = true,
                    liveTrace = emptyList(),
                    liveStream = "",
                    appBuild = host.vorv.appbuild.AppBuildCard(),
                )
            }
            host.vorv.service.AgentService.start(appContext, "Building an app…")
            val power = appContext.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            val lock = power.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "vorv:app-build")
            lock.setReferenceCounted(false)
            // A build is minutes, not seconds. The cap only stops a forgotten lock.
            lock.acquire(30 * 60 * 1000L)
            // Finding 16: every app build is a task row so the Tasks tab can
            // show it, and the row ends honestly in finally below. Order 9:
            // a resumed job reuses the earlier failed row for the same request.
            var task = AgentTask(
                prompt = sentence,
                status = "in_progress",
                startedAt = System.currentTimeMillis(),
            )
            var taskRecorded = false
            try {
                task = host.vorv.appbuild.AppResumeReconcile.taskForStart(db.taskDao(), sentence, resuming)
                taskRecorded = true
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (t: Throwable) {
                host.vorv.tools.Attempt.note("record app build task", t)
            }
            var text = ""
            var completed = false
            try {
                val ctx = host.vorv.tools.ToolContext(
                    taskId = task.id,
                    iteration = 0,
                    workspaceUri = _state.value.workspaceUri,
                    decidePlan = { request -> consent.request(request) },
                )
                val selectedRoutes = appRoutesOverride?.invoke() ?: host.vorv.tools.Attempt.orDefault(
                    "reading the app-build route list",
                    emptyList(),
                ) {
                    val pid = prefs.cloudProviderId.first().let(::normalizeProviderId)
                    host.vorv.llm.provider.ProviderPool.routesFor(
                        pid,
                        prefs.cloudBaseUrl.first(),
                        prefs.cloudCustomModel.first(),
                        secrets.keys.value,
                        includeKeyless = true,
                    ).map { r ->
                        host.vorv.appbuild.AppBuildModel.Route(
                            label = r.label,
                            baseUrl = r.baseUrl,
                            model = r.modelId,
                            key = r.apiKey,
                        )
                    }
                }
                val lessonMeaning = host.vorv.knowledge.MemoryMeaningIndex(db, knowledgeEmbedder)
                val job = host.vorv.appbuild.AppJob(
                    context = appContext,
                    projectsRoot = projectsRoot,
                    sentence = sentence,
                    keyFor = { id -> secrets.keyFor(id) },
                    selectedRoutes = selectedRoutes,
                    ctx = ctx,
                    onCard = { card -> _state.update { it.copy(appBuild = card) } },
                    recallLessons = { s ->
                        host.vorv.appbuild.JobLessons.recall(
                            db = db,
                            meaning = lessonMeaning,
                            meaningEnabled = prefs.meaningRecall.first(),
                            sentence = s,
                        )
                    },
                )
                val card = job.run()
                // Order 11: keep what this job planned, what failed and how it
                // was fixed, as a real memory note for later jobs. A lesson
                // write never changes the job's result.
                withContext(kotlinx.coroutines.NonCancellable) {
                    try {
                        val dir = projectsRoot.listFiles()
                            ?.filter { it.isDirectory }
                            ?.sortedByDescending { it.lastModified() }
                            ?.firstOrNull { host.vorv.appbuild.JobStore.load(it)?.sentence == sentence }
                        val saved = dir?.let { host.vorv.appbuild.JobStore.load(it) }
                        if (dir != null && saved != null) {
                            val record = host.vorv.appbuild.JobLessons.record(sentence, dir.name, saved, card)
                            val id = host.vorv.appbuild.JobLessons.remember(db, record, knowledgeWebMeaning)
                            db.knowledgeDao().getActive(id)?.let { row ->
                                host.vorv.tools.Attempt.of("index the app job lesson for meaning recall") {
                                    lessonMeaning.index(listOf(row))
                                }
                            }
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        host.vorv.tools.Attempt.note("save app job lesson", t)
                    }
                }
                text = card.summary()
                // Only a real build with a passed phone test counts as done.
                completed = card.built.isNotBlank() && card.tested.isNotBlank() &&
                    card.tested.contains("passed") && !card.tested.contains("failed")
            } catch (e: kotlinx.coroutines.CancellationException) {
                text = "App build stopped by you. Nothing more will run."
            } catch (e: Exception) {
                text = "App build failed: ${e.message ?: e.javaClass.simpleName}. " +
                    "Nothing is claimed as working."
            } catch (e: Throwable) {
                text = "App build failed: ${e.message ?: e.javaClass.simpleName}. " +
                    "Nothing is claimed as working."
            } finally {
                if (lock.isHeld) lock.release()
                if (taskRecorded) {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                        try {
                            if (completed) {
                                db.taskDao().complete(task.id, text, "completed")
                            } else {
                                db.taskDao().fail(
                                    task.id,
                                    text.ifBlank { "App build failed without a message." },
                                )
                            }
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (t: Throwable) {
                            host.vorv.tools.Attempt.note("finish app build task row", t)
                        }
                    }
                }
            }
            if (staleCards.isNotEmpty()) {
                // The old card is updated in place, so it shows what really
                // happened instead of "Built: not yet" beside a finished job.
                val ids = staleCards.map { it.id }.toSet()
                _state.update { st ->
                    st.copy(
                        messages = st.messages.map { m -> if (m.id in ids) m.copy(content = text) else m },
                        busy = false,
                    )
                }
                withContext(kotlinx.coroutines.NonCancellable) {
                    for (card in staleCards) {
                        try {
                            db.chatMessageDao().insert(
                                host.vorv.data.entity.ChatMessageEntity(
                                    id = card.id,
                                    ts = card.ts,
                                    role = "assistant",
                                    content = text,
                                    citationsJson = "[]",
                                ),
                            )
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (t: Throwable) {
                            host.vorv.tools.Attempt.note("update old app card after resume", t)
                        }
                    }
                }
            } else {
                val msg = ChatMessage(role = "assistant", content = text, learnable = false)
                _state.update { it.copy(messages = it.messages + msg, busy = false) }
                persistChat(msg)
            }
        }
    }

    /**
     * Order 9: repair the older row and card left behind by an interrupted
     * app build once its saved job is FINISHED. The summary comes from the
     * saved steps and the APK on disk, never from a guess.
     */
    private suspend fun reconcileFinishedAppJobs() {
        val root = host.vorv.appbuild.AppJob.projectsRoot(appContext)
        val dirs = root.listFiles()?.filter { it.isDirectory }?.sortedByDescending { it.lastModified() } ?: return
        for (dir in dirs) {
            val state = host.vorv.appbuild.JobStore.load(dir) ?: continue
            val summary = host.vorv.appbuild.AppResumeReconcile.finishedSummary(dir, state) ?: continue
            try {
                db.taskDao().completeOpenForPrompt(state.sentence, summary)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (t: Throwable) {
                android.util.Log.w("Vorv/AppJob", "old task row not repaired: ${t.message}")
            }
            val stale = host.vorv.appbuild.AppResumeReconcile
                .staleCardsFor(_state.value.messages, state.sentence)
            if (stale.isNotEmpty()) {
                val ids = stale.map { it.id }.toSet()
                _state.update { st ->
                    st.copy(messages = st.messages.map { m -> if (m.id in ids) m.copy(content = summary) else m })
                }
                for (card in stale) {
                    try {
                        db.chatMessageDao().insert(
                            host.vorv.data.entity.ChatMessageEntity(
                                id = card.id,
                                ts = card.ts,
                                role = "assistant",
                                content = summary,
                                citationsJson = "[]",
                            ),
                        )
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        android.util.Log.w("Vorv/AppJob", "old card not repaired: ${t.message}")
                    }
                }
            }
        }
    }

    /**
     * Send a chat message — kicks off the ReAct kernel.
     * Gating is honest: local mode needs the downloaded model; cloud mode needs an API key.
     * Overall task timeout is mode-aware (audit M-3).
     *
     * v0.6.16: a busy task no longer locks the user out. "stop"/"cancel"/
     * "abort" cancels the running task; anything else gets an honest
     * local reply instead of the old silent drop (the send button is
     * enabled while busy for exactly this).
     */
    fun send(message: String) {
        val trimmed = message.trim()
        if (trimmed.isEmpty()) return

        // ---- v0.6.16: honest busy-send (was: silent drop — the user was
        //      locked in with no way to even say "stop") ----
        if (_state.value.busy) {
            val lower = trimmed.lowercase().trimEnd('.', '!', '?')
            val busyEcho = ChatMessage(role = "user", content = trimmed, learnable = false)
            _state.update { it.copy(messages = it.messages + busyEcho) }
            persistChat(busyEcho)   // M1: the echo is part of the conversation
            if (lower == "stop" || lower == "cancel" || lower == "abort" || lower == "stop it") {
                stopCurrentTask()
            } else {
                val hint = ChatMessage(role = "assistant",
                    content = "I'm still working on the previous task. To cancel it, tap ■ STOP " +
                        "in the header (or send \"stop\"), then resend your message.",
                    learnable = false)
                _state.update { it.copy(messages = it.messages + hint) }
                persistChat(hint)   // M1
            }
            return
        }

        val s = _state.value
        // 0.9.18 — the gate reads the SAME resolution as the header, so the two
        // can no longer disagree (screenshot 3: header named a custom model,
        // every message answered "I have no brain to think with yet").
        val resolved = BrainChoice.resolve(brainFacts(s))
        val engineAvailable = resolved.usable
        if (!engineAvailable) {
            val why = resolved.reason ?: "no brain is configured yet"
            val hint = if (s.llmMode == "local") {
                "I cannot answer: $why\n\nOpen Setup → download the on-phone coder " +
                    "(5.31 GB for OmniCoder-9B, one time), or add a cloud key there. Then I work."
            } else {
                "I cannot answer: $why\n\nTwo ways to give me a brain:\n\n" +
                    "1. Setup → your provider key → Save & Test (a real reply is required before it counts).\n" +
                    "2. Setup → download the on-phone coder (~5.31 GB, one time) — offline, no key.\n\n" +
                    "Setup → Brain health lists every piece and what is wrong with it."
            }
            val echo = ChatMessage(role = "user", content = trimmed)
            val hintMsg = ChatMessage(role = "assistant", content = hint, learnable = false)
            _state.update {
                it.copy(messages = it.messages + echo + hintMsg)
            }
            persistChat(echo)     // M1: the whole exchange persists — including
            persistChat(hintMsg)  // the honest "not configured yet" answers
            return
        }

        val userMsg = ChatMessage(role = "user", content = trimmed)
        _state.update {
            it.copy(
                messages = it.messages + userMsg,
                busy = true,
                liveTrace = emptyList(),
                liveStream = "",
                failoverLabel = null,   // A-267: this turn has not answered yet
            )
        }
        persistChat(userMsg)   // M1

        // v0.8.0 — learn from EVERY message: operator identity, preferences,
        // taught facts. Learning failure must never break the task.
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { memoryLearner.ingestUserMessage(trimmed) }
        }

        // Only a clear request to build an app is a job of its own: app code
        // owns the loop, the model writes one file per call. A message that
        // merely mentions an app stays with the kernel.
        if (host.vorv.appbuild.AppRequest.isAppRequest(trimmed)) {
            startAppJob(trimmed)
            return
        }

        currentTaskJob = viewModelScope.launch(Dispatchers.IO) {
            // The task's own Job, so the tail below can tell "I am still the
            // running task" from "the user already started a new one". send()
            // clears busy as soon as the answer is in, while the DB writes run
            // on, so a fast second message can own currentTaskJob before this
            // block reaches its finally.
            val self = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
            val task = AgentTask(prompt = trimmed, status = "in_progress", startedAt = System.currentTimeMillis())
            db.taskDao().insert(task)
            // Checkpoint before the first LLM call: a crash during planning is
            // still a task worth resuming.
            val started = host.vorv.kernel.TaskState(
                taskId = task.id,
                prompt = trimmed,
                startedAt = task.startedAt ?: task.createdAt,
                updatedAt = System.currentTimeMillis(),
            )
            activeTaskState = started
            runCatching { taskStateStore.checkpoint(started) }

            try {
                // Reasoning core: ingest user statements/corrections before the
                // controller or model sees the turn. Failure to learn must not
                // stop the task.
                host.vorv.tools.Attempt.of("learn user statement with reasoning core") {
                    reasoningCore.ingestUserMessage(trimmed, taskId = task.id)
                }
                val early = host.vorv.tools.Attempt.of("ask reasoning controller") {
                    reasoningCore.decide(
                        trimmed,
                        reasoningCore.workingMemory,
                        host.vorv.reason.Controller.Budget(),
                    )
                }
                when (early) {
                    is host.vorv.reason.Controller.Action.Answer -> {
                        val answerMsg = ChatMessage(
                            role = "assistant",
                            content = early.text,
                            citations = early.derivation.evidenceIds.distinct().take(4).map {
                                host.vorv.tools.Citation("memory", it, "reasoning evidence")
                            },
                            replyTo = trimmed,
                        )
                        _state.update {
                            it.copy(
                                messages = it.messages + answerMsg,
                                busy = if (currentTaskJob === self) false else it.busy,
                                liveTrace = if (currentTaskJob === self) emptyList() else it.liveTrace,
                                liveStream = if (currentTaskJob === self) "" else it.liveStream,
                            )
                        }
                        persistChat(answerMsg)
                        db.taskDao().complete(task.id, early.text.take(500), "completed")
                        tellHim(task.id, trimmed, true, early.text)
                        host.vorv.tools.Attempt.of("record reasoning answer episode") {
                            db.episodeDao().insert(
                                Episode(
                                    kind = "reasoning",
                                    summary = "Answered from proof: ${early.term.key} " +
                                        "confidence ${host.vorv.reason.Controller.format(early.confidence)} " +
                                        "evidence ${early.derivation.evidenceIds.joinToString(",")}",
                                ),
                            )
                        }
                        host.vorv.tools.Attempt.of("clear task checkpoint after reasoning answer") {
                            taskStateStore.clearCurrent()
                        }
                        return@launch
                    }
                    is host.vorv.reason.Controller.Action.Stop -> {
                        val stopText = "Stopped: ${early.reason}"
                        val stopMsg = ChatMessage(
                            role = "assistant",
                            content = stopText,
                            learnable = false,
                            replyTo = trimmed,
                        )
                        _state.update {
                            it.copy(
                                messages = it.messages + stopMsg,
                                busy = if (currentTaskJob === self) false else it.busy,
                                liveTrace = if (currentTaskJob === self) emptyList() else it.liveTrace,
                                liveStream = if (currentTaskJob === self) "" else it.liveStream,
                            )
                        }
                        persistChat(stopMsg)
                        db.taskDao().fail(task.id, early.reason.take(300))
                        tellHimFailed(task.id, trimmed, early.reason)
                        host.vorv.tools.Attempt.of("record reasoning stop episode") {
                            db.episodeDao().insert(
                                Episode(kind = "reasoning", summary = "Stopped by controller: ${early.reason}"),
                            )
                        }
                        return@launch
                    }
                    else -> Unit
                }

                // Start the foreground service only on the model/kernel path.
                // A fast controller answer finishes here, and starting then
                // stopping a foreground service before startForeground() makes
                // Android throw ForegroundServiceDidNotStartInTimeException.
                host.vorv.service.AgentService.start(appContext, "Working: ${trimmed.take(40)}")

                val chosenMode = prefs.llmMode.first()
                // 0.9.18 — the key belongs to the SELECTED provider.
                val providerId = prefs.cloudProviderId.first()
                    .let(::normalizeProviderId)
                val key = secrets.keyFor(providerId)
                val choice = ModelChoice.fromId(prefs.localModelId.first())
                // No cloud key but an on-phone coder in storage: the coder answers,
                // and the header says so. Never a silent engine switch — the label
                // and the episode log both name the brain that actually ran.
                //
                // 0.9.19 — the gate and the header now read the SAME answer. When
                // nothing can reply, the task stops with the reason in the chat
                // instead of spending a minute discovering it.
                // #240: a removed model id saved in Setup used to be sent
                // first on every task, 404, and be saved again — a cycle that
                // nothing broke. Clear it (and an address saved for the
                // removed provider) before this task builds its route.
                val savedBaseUrl = prefs.cloudBaseUrl.first()
                val savedModel = prefs.cloudCustomModel.first()
                val usableModel = usableSavedModel(savedModel)
                if (usableModel != savedModel) {
                    prefs.setCloudCustomModel("")
                    prefs.setCloudBaseUrl("")
                }
                val taskModel = host.vorv.llm.provider.ProviderRegistry
                    .normalizeSavedModel(providerId, usableModel)
                if (taskModel != savedModel && usableModel == savedModel) {
                    // The old small NVIDIA default is replaced in place; this
                    // is not a removed id, so the owner's address is kept.
                    prefs.setCloudCustomModel(taskModel)
                }
                val cloudBaseUrl = host.vorv.llm.provider.BrainTarget
                    .baseFor(savedBaseUrl, providerId)
                val customModel = host.vorv.llm.provider.BrainTarget
                    .modelFor(taskModel, providerId)
                val route = host.vorv.llm.provider.ProviderPool
                    .routesFor(providerId, savedBaseUrl, taskModel, secrets.keys.value, includeKeyless = true)
                    .firstOrNull()
                val effectiveProviderId = route?.providerId ?: providerId
                val effectiveProvider = host.vorv.llm.provider.ProviderRegistry
                    .byId(effectiveProviderId)
                    ?: host.vorv.llm.provider.ProviderRegistry
                        .byIdOrCustom(effectiveProviderId, route?.baseUrl ?: cloudBaseUrl)
                val facts = brainFacts(_state.value).copy(
                    llmMode = chosenMode,
                    providerId = effectiveProviderId,
                    providerLabel = effectiveProvider.label,
                    keyPresent = route?.let { it.keyOptional || it.apiKey.isNotBlank() } ?: key.isNotBlank(),
                    keyReadError = null,
                    baseUrl = route?.baseUrl ?: cloudBaseUrl,
                    modelId = route?.modelId ?: host.vorv.llm.provider.BrainTarget
                        .resolveFor(savedBaseUrl, customModel, providerId).modelId,
                    localModelId = choice.id,
                    localDownloaded = ModelManager.isDownloaded(choice),
                )
                val resolved = BrainChoice.resolve(facts)
                if (!resolved.usable) {
                    throw IllegalStateException(resolved.reason ?: resolved.notice ?: "no brain can answer yet")
                }
                val mode = resolved.mode
                if (mode != chosenMode) {
                    runCatching {
                        db.episodeDao().insert(
                            Episode(
                                kind = "lesson",
                                summary = "No cloud key — this task ran on the on-phone coder (${choice.id})",
                            )
                        )
                    }
                }
                val autoFallback = prefs.autoFallback.first()
                val wsUri = _state.value.workspaceUri.ifBlank { null }

                modelRepository.markBusy(true)
                val llm: Llm = modelRepository.activeEngine(
                    mode, key, choice, autoFallback, cloudBaseUrl, customModel,
                    providerFallbacks = providerFallbacks(cloudBaseUrl, customModel),
                    onFailover = ::recordProviderFailover,
                    router = router,
                )

                // v0.7.0: every cloud→offline takeover is recorded with its
                // REAL reason in the episode log — a fallback is visible,
                // never a silent engine swap.
                (llm as? FallbackLlm)?.onEngineSwitch = { from, to, reason ->
                    viewModelScope.launch(Dispatchers.IO) {
                        runCatching {
                            db.episodeDao().insert(
                                Episode(
                                    kind = "fallback",
                                    summary = if (to.contains("offline", ignoreCase = true) ||
                                        to.contains("on-device", ignoreCase = true) ||
                                        to.contains("NPU", ignoreCase = true)
                                    ) {
                                        "Cloud engine failed mid-task — continuing on the offline engine"
                                    } else {
                                        "Offline engine could not fit the prompt — continuing on the online engine"
                                    },
                                    detailsJson = "{\"from\":\"${from.replace("\"", "'")}\"," +
                                        "\"to\":\"${to.replace("\"", "'")}\"," +
                                        "\"reason\":\"${reason.replace("\"", "'").take(300)}\"}",
                                )
                            )
                        }
                    }
                }

                // Night session 2026-11-08 — conversation continuity: the
                // model used to receive ONLY this message (kernel.run starts
                // a fresh [system, user(prompt)] every task), so "try again"
                // arrived as two words in a void. Recent turns now ride
                // along, budget-aware per engine — see buildPromptWithContext.
                val promptWithContext = buildPromptWithContext(trimmed, localEngine = mode == "local")
                // The owner's rule: once a task is accepted it runs until it is
                // done, it fails, or he presses STOP. No wall clock cuts it off.
                // A timed-out model request is reported and retried inside the
                // kernel, with a stuck breaker after repeated timeouts.
                val result = kernel.run(
                    task.id, promptWithContext, llm, wsUri,
                    confirm = { q -> needsHimThenAllowed(task.id, trimmed, q) { requestConfirmation(q) } },
                    decide = { q -> needsHimThen(task.id, trimmed, q) { consent.requestDecision(q) } },
                    decidePlan = { req ->
                        if (req.plan.complete) {
                            needsHimThen(task.id, trimmed, req.message) { consent.request(req) }
                        } else {
                            consent.request(req)
                        }
                    },
                )

                val assistantMsg = ChatMessage(
                    role = "assistant",
                    content = result.answer,
                    citations = result.citations,
                    replyTo = trimmed,   // #176: the prompt this answer answered
                )
                // The answer always joins the conversation; busy/liveTrace are
                // this task's to clear only if it is still the running one.
                _state.update {
                    it.copy(
                        messages = it.messages + assistantMsg,
                        busy = if (currentTaskJob === self) false else it.busy,
                        liveTrace = if (currentTaskJob === self) emptyList() else it.liveTrace,
                        liveStream = if (currentTaskJob === self) "" else it.liveStream,
                    )
                }
                persistChat(assistantMsg)   // M1
                db.taskDao().complete(task.id, result.answer.take(500), if (result.ok) "completed" else "failed")
                // docs/RULES.md: tell him it ended, if he is not looking.
                tellHim(task.id, trimmed, result.ok, result.answer)
                // Success retires the checkpoint; a failed attempt stays as the
                // resume point so "try again" starts from real progress.
                val finished = activeTaskState
                if (result.ok) {
                    // Only a task that actually carried the checkpoint retires
                    // it; an unrelated success must not erase saved work.
                    if (resumedArchiveThisTask) {
                        runCatching { taskStateStore.clear() }
                    } else {
                        runCatching { taskStateStore.clearCurrent() }
                    }
                } else if (finished != null) {
                    runCatching {
                        taskStateStore.fail(
                            finished,
                            lastAnswer = result.answer,
                            replaceExisting = resumedArchiveThisTask,
                        )
                    }
                }

                // Reasoning core: completed tool calls that wrote memory become
                // tool-weighted evidence (0.9), stronger than a casual assertion.
                host.vorv.tools.Attempt.of("observe task tool results with reasoning core") {
                    val calls = db.toolCallDao().forTask(task.id)
                    for (call in calls) {
                        reasoningCore.observeToolResult(
                            toolName = call.toolName,
                            inputJson = call.inputJson,
                            output = call.outputJson,
                            ok = call.exitCode == 0,
                            taskId = task.id,
                            citationRef = call.id,
                            now = call.ts,
                        )
                    }
                }

                // v0.8.0 — the task's outcome becomes a lesson node wired
                // into the knowledge web, with the REAL tool roster.
                runCatching {
                    val toolNames = db.toolCallDao().forTask(task.id).map { it.toolName }
                    memoryLearner.ingestOutcome(trimmed, result.ok, toolNames, result.iterations)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                // v0.6.16: the user pressed STOP (header button or "stop" in
                // chat). Honest, immediate, final. DB write needs
                // NonCancellable — suspend calls in a cancelled coroutine
                // throw on entry.
                val stoppedMsg = ChatMessage(
                    role = "assistant",
                    content = "Stopped — you cancelled this task. Original task: \"${trimmed.take(200)}\". " +
                        "Work already done is preserved in the Tasks tab; partial tool history is intact.",
                    learnable = false,   // A-268: the app wrote this, not the model
                )
                _state.update {
                    it.copy(
                        messages = it.messages + stoppedMsg,
                        busy = if (currentTaskJob === self) false else it.busy,
                        liveTrace = if (currentTaskJob === self) emptyList() else it.liveTrace,
                        liveStream = if (currentTaskJob === self) "" else it.liveStream,
                    )
                }
                persistChat(stoppedMsg)   // M1
                withContext(kotlinx.coroutines.NonCancellable) {
                    runCatching {
                        activeTaskState?.let {
                            taskStateStore.interrupt(
                                it,
                                lastAnswer = "Stopped by the user.",
                                replaceExisting = resumedArchiveThisTask,
                            )
                        }
                    }
                    runCatching { db.taskDao().fail(task.id, "stopped by user") }
                }
                throw e
            } catch (e: Exception) {
                val errMsg = ChatMessage(role = "assistant", content = "Error: ${e.message}", learnable = false)
                _state.update {
                    it.copy(
                        messages = it.messages + errMsg,
                        busy = if (currentTaskJob === self) false else it.busy,
                        liveTrace = if (currentTaskJob === self) emptyList() else it.liveTrace,
                        liveStream = if (currentTaskJob === self) "" else it.liveStream,
                    )
                }
                persistChat(errMsg)   // M1
                // F-11: fail() is a Room write inside the catch of a coroutine
                // with no outer guard. If the database is unavailable the
                // original error would be replaced by an unexplained second one
                // and the task row would stay in_progress forever.
                runCatching {
                    activeTaskState?.let {
                        taskStateStore.fail(
                            it,
                            lastAnswer = "Error: ${e.message ?: e.javaClass.simpleName}",
                            replaceExisting = resumedArchiveThisTask,
                        )
                    }
                }
                runCatching { db.taskDao().fail(task.id, e.message ?: "unknown") }
                tellHimFailed(task.id, trimmed, e.message)
            } catch (e: Throwable) {
                // 0.9.51: an Error (not an Exception) escaped this block, so the
                // task row stayed IN_PROGRESS forever. Record it as failed.
                val why = "${e.javaClass.simpleName}: ${e.message ?: "no message"}"
                val errMsg = ChatMessage(role = "assistant", content = "Error: $why", learnable = false)
                _state.update {
                    it.copy(
                        messages = it.messages + errMsg,
                        busy = if (currentTaskJob === self) false else it.busy,
                        liveTrace = if (currentTaskJob === self) emptyList() else it.liveTrace,
                        liveStream = if (currentTaskJob === self) "" else it.liveStream,
                    )
                }
                persistChat(errMsg)
                try {
                    activeTaskState?.let {
                        taskStateStore.fail(it, lastAnswer = "Error: $why", replaceExisting = resumedArchiveThisTask)
                    }
                } catch (t: Throwable) {
                    host.vorv.tools.Attempt.note("mark task checkpoint failed", t)
                }
                try {
                    db.taskDao().fail(task.id, why)
                } catch (t: Throwable) {
                    host.vorv.tools.Attempt.note("mark task row failed", t)
                }
                tellHimFailed(task.id, trimmed, why)
            } finally {
                // Only the OWNER of currentTaskJob may clear it. A second task
                // started while this one wrote its result would otherwise lose
                // its STOP handle, and markBusy(false) would let the local
                // model be swapped out from under it.
                if (currentTaskJob === self) {
                    currentTaskJob = null
                    activeTaskState = null
                    resumedArchiveThisTask = false
                    modelRepository.markBusy(false)
                    host.vorv.service.AgentService.stop(appContext)
                }
                // v0.6.17: the task may have tripped the dead-shell breaker
                // or completed the first verified round-trip — the Setup
                // checklist must show the truth the moment the task ends,
                // not stay stale until the user taps something.
                refreshSessionGrants()
            }
        }
    }

    // ------------------------------------------------------- conversation continuity

    /**
     * Night session 2026-11-08 — the amnesia fix (see [ConversationPrompt]
     * for the full story and the frozen-signature constraint). The pure
     * builder lives in the kernel package so it is unit-testable without
     * Android; this wrapper just feeds it the live chat state.
     *
     * v0.8.0 — SUSPEND: the knowledge web is now woven in here too. The
     * associative activation (KnowledgeGraph.activate) runs over the learned
     * graph, its section (KnowledgePrompt.section) is appended after the
     * conversation window, and the woken nodes get touched (use strengthens
     * memory). runCatching guards the whole wake-up: a brain that fails to
     * wake must never kill the task — the prompt ships without the web.
     */
    internal suspend fun buildPromptWithContext(newMessage: String, localEngine: Boolean): String {
        val base = host.vorv.kernel.ConversationPrompt.build(
            newMessage = newMessage,
            // The current user message was ALREADY appended to state by
            // send() before this runs — drop it; it is delivered as the
            // [New message] section, never duplicated inside the history.
            history = _state.value.messages
                .dropLast(1)
                .map { host.vorv.kernel.ConversationPrompt.Turn(it.role, it.content) },
            localEngine = localEngine,
        )
        val web = runCatching { knowledgeSection(newMessage, localEngine) }.getOrDefault("")
        val withWeb = if (web.isBlank()) base else "$base\n\n$web"
        resumedArchiveThisTask = false
        val checkpoint = runCatching { taskStateStore.readInterrupted() }.getOrNull()
        val resume = checkpoint != null &&
            host.vorv.kernel.TaskStatePrompt.isResumeRequest(newMessage, checkpoint)
        if (resume) resumedArchiveThisTask = true
        val withTask = if (checkpoint != null && resume) {
            "$withWeb\n\n${host.vorv.kernel.TaskStatePrompt.section(checkpoint, System.currentTimeMillis())}"
        } else {
            withWeb
        }
        val reasoning = host.vorv.tools.Attempt.orDefault("build reasoning prompt section", "") {
            reasoningCore.promptSection(newMessage, localEngine)
        }
        val withReasoning = if (reasoning.isBlank()) withTask else "$withTask\n\n$reasoning"
        return "$withReasoning\n\n${projectSection(newMessage)}"
    }

    /**
     * Plan Step 7: the agent is shown the project it has open — outline, the code
     * nearest this request, and whatever could not be indexed. Before this, the
     * whole `host.vorv.project` package was never called from the app, so the
     * agent answered about code it had never seen.
     */
    private suspend fun projectSection(message: String): String {
        val uri = _state.value.workspaceUri
        // The two places are independent: with no phone folder the computer
        // side is still read, and with no computer the phone side still is.
        val computer = host.vorv.project.ComputerFiles.forApp(appContext.filesDir).summary()
        if (uri.isBlank()) {
            return host.vorv.project.ProjectContext.build(null, message, computer = computer)
        }
        val section = host.vorv.tools.Attempt.of("index the open project for this prompt") {
            host.vorv.project.ProjectIndexCache.section(appContext, uri, message, computer = computer)
        }
        val fallback = "## Project\nThe project folder could not be indexed, and the reason " +
            "was written to the log. Do not guess what is in it; say the index failed."
        return section ?: host.vorv.project.ProjectContext.withComputer(fallback, computer)
    }

    /**
     * Wake the knowledge web for [message]: activate, strengthen the woken
     * nodes, format the section. Blank when nothing associates.
     */
    /**
     * Runs the idempotent upgrade repair once per process. Called at start and
     * before the first prompt, so a fact taught on an older build is in the
     * web even if the user sends a message before the boot coroutine finishes.
     */
    private suspend fun repairKnowledgeWebOnce() {
        if (knowledgeWebRepairDone) return
        val ok = host.vorv.tools.Attempt.of("repair the knowledge web once at start or before the first prompt") {
            host.vorv.knowledge.KnowledgeWebRepair.run(db)
        } != null
        if (ok) knowledgeWebRepairDone = true
    }

    private suspend fun knowledgeSection(message: String, localEngine: Boolean): String {
        repairKnowledgeWebOnce()
        val dao = db.knowledgeGraphDao()
        // Prompt filter only: a stored question is not a fact, and a lesson
        // node repeats the task prompt. Lesson rows stay saved and active;
        // they are just not woken into the prompt.
        val nodeRows = dao.recentNodes(500).filterNot {
            it.kind == "lesson" || it.source == "task-outcome" ||
                host.vorv.knowledge.MemoryCorrections.looksLikeQuestion(it.content)
        }
        if (nodeRows.isEmpty()) return ""
        val edgeRows = dao.recentEdges(1000)
        val nodes = nodeRows.map {
            host.vorv.knowledge.KnowledgeGraph.Node(it.id, it.kind, it.topic, it.content, it.salience, it.accessCount)
        }
        val edges = edgeRows.map {
            host.vorv.knowledge.KnowledgeGraph.Edge(it.fromId, it.toId, it.relation, it.weight, ts = it.ts)
        }
        // Meaning nearness seeds the web even when no word matches; when the
        // meaning index is off/unavailable the word path still works.
        val nearness = host.vorv.tools.Attempt.orDefault(
            "seed the knowledge web by meaning",
            emptyMap(),
        ) { knowledgeWebMeaning.seedScores(message, nodeRows) }
        val baseActivation = host.vorv.knowledge.KnowledgeGraph.activate(
            message,
            nodes,
            edges,
            maxNodes = if (localEngine) 8 else 16,
            maxEdges = if (localEngine) 6 else 12,
            nearness = nearness,
            now = System.currentTimeMillis(),
        )
        if (baseActivation.nodes.isEmpty()) return ""
        // Recombination across unrelated notes: carry real remote notes side
        // by side in the prompt so the model can combine them in thought.
        val recombinations = host.vorv.tools.Attempt.orDefault(
            "recombine unrelated knowledge-web notes",
            emptyList(),
        ) {
            knowledgeWebMeaning.recombinations(
                baseActivation,
                nodeRows,
                maxPairs = if (localEngine) 1 else 2,
            )
        }
        val activation = baseActivation.copy(recombinations = recombinations)

        // Use strengthens: each woken node's salience is decay-adjusted
        // then bumped; accessCount++ and lastAccessedAt=now via touch().
        val now = System.currentTimeMillis()
        val shown = LinkedHashMap<String, host.vorv.knowledge.KnowledgeGraph.Node>()
        activation.nodes.forEach { shown[it.id] = it }
        activation.recombinations.forEach { r ->
            shown[r.a.id] = r.a
            shown[r.b.id] = r.b
        }
        for (n in shown.values) {
            val lastAccess = nodeRows.firstOrNull { it.id == n.id }?.lastAccessedAt
            val decayed = host.vorv.knowledge.KnowledgeGraph.decay(n.salience, lastAccess, now)
            runCatching { dao.touch(n.id, (decayed + 0.05f).coerceAtMost(1f), now) }
        }

        val operator = dao.operator()?.name
        return host.vorv.kernel.KnowledgePrompt.section(activation, operator, localEngine)
    }

    // ------------------------------------------------------- boot self-diagnosis

    /** Once-per-process guard for [selfDiagnoseOnBoot] (survives activity recreation). */
    @Volatile
    private var bootDiagnosisStarted = false

    /**
     * Night session 2026-11-08 (screen recording 20:32): the user's contract
     * is "when you crash, YOU read the crash report and fix it — I see the
     * report only after you're done." Reality was inverted: the crash dialog
     * pushed the raw report at the USER, and "did you see the crash report?"
     * could only be answered "I don't have any" — no tool reached the crash
     * artifacts at all. This is the missing half: on boot after a crash the
     * agent gets the job directly, reads its own reports (crash_logs tool),
     * and reports back; the dialog stays as the fallback.
     *
     * Guard checks run synchronously; a false return tells the caller
     * (MainActivity) to show the crash dialog instead. The task prompt is
     * system-authored and never masquerades as a user message — the
     * persisted kickoff note says plainly what Vorv is doing.
     */
    fun selfDiagnoseOnBoot(
        hasJavaReport: Boolean,
        bootTrace: String,
        previousBootCrashed: Boolean,
        rolledBackPatches: List<String> = emptyList(),
        repairSummary: String? = null,
        evidenceDetail: String? = null,
    ): Boolean {
        if (bootDiagnosisStarted) return true
        val s = _state.value
        if (s.busy) return false
        // #171: the same gate send() uses. A cloud key that is hard-failing
        // (401/403/404, or a retired model) cannot answer, so starting a boot
        // diagnosis on it only produces a failure report.
        if (!BrainChoice.resolve(brainFacts(s)).usable) return false
        bootDiagnosisStarted = true

        val situation = when {
            hasJavaReport ->
                "A Java crash report was written by CrashReportWorker — it is in crash_logs/."
            previousBootCrashed ->
                "The previous boot was ended by a crash. Evidence: " +
                    (evidenceDetail ?: "recorded in the crash report") +
                    ". A synthesized report may be in crash_logs/, and watchdog detections " +
                    "may be in watchdog/."
            else ->
                "The watchdog detected a mid-session process death (watchdog/ has the detection)."
        }

        val prompt = buildString {
            appendLine("[Automatic boot task — Vorv crashed last session]")
            appendLine("You (Vorv) crashed. Find out why, and fix yourself if a code fix is possible.")
            appendLine()
            appendLine("What is known: $situation")
            if (!repairSummary.isNullOrBlank()) {
                appendLine("Already done automatically this boot (do not repeat it): $repairSummary")
                appendLine("The record is in crash_repairs/ — read it before proposing anything.")
            }
            if (bootTrace.isNotBlank()) {
                appendLine("Last breadcrumbs before death (tail of the previous boot trace — the full trace is readable via crash_logs):")
                appendLine(bootTrace.trim().takeLast(600))
            }
            if (rolledBackPatches.isNotEmpty()) {
                appendLine("Probation gate: ${rolledBackPatches.size} hot-patch(es) were rolled back this boot " +
                    "(a patch was followed by a crash in a class it overrides): " +
                    rolledBackPatches.joinToString(", ") + ". Mention this in your report.")
            }
            appendLine("All crash artifacts are ON THIS DEVICE — read them yourself with the crash_logs tool (action=list, then action=read).")
            appendLine()
            appendLine("Steps:")
            appendLine("1. crash_logs action=list — see every report that exists.")
            appendLine("2. Read the newest relevant report(s) in full.")
            appendLine("3. State the root cause as precisely as the evidence allows. If the evidence only supports \"native crash, no Java stack\", say exactly that — never invent a stack trace, class name, or line number.")
            appendLine("4. If a code fix is possible, use self_fix. The patch still needs the user's approval — describe it clearly when the consent dialog appears.")
            appendLine("5. If no fix applies, say plainly what you found and what evidence would be needed.")
            appendLine()
            appendLine("Report your findings in plain language. Do not ask the user to paste or fetch anything — you can read all of it yourself.")
        }

        val kickoff = ChatMessage(
            role = "assistant",
            content = "I crashed last session. I'm reading my own crash reports now — " +
                "I'll tell you what I find, and if I can fix it, you'll get the patch to approve.",
            learnable = false,   // A-268: a boot note, not a turn
        )
        _state.update {
            it.copy(
                messages = it.messages + kickoff,
                busy = true,
                liveTrace = emptyList(),
                liveStream = "",
                failoverLabel = null,   // A-267: this turn has not answered yet
            )
        }
        persistChat(kickoff)

        currentTaskJob = viewModelScope.launch(Dispatchers.IO) {
            // Same ownership rule as send(): the tail must not clear a task
            // the user started in the meantime.
            val self = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
            val bootPrompt = "[boot self-diagnosis] $situation"
            val task = AgentTask(
                prompt = bootPrompt,
                status = "in_progress",
                startedAt = System.currentTimeMillis(),
            )
            db.taskDao().insert(task)
            val bootState = host.vorv.kernel.TaskState(
                taskId = task.id,
                prompt = bootPrompt,
                startedAt = task.startedAt ?: task.createdAt,
                updatedAt = System.currentTimeMillis(),
            )
            activeTaskState = bootState
            runCatching { taskStateStore.checkpoint(bootState) }
            host.vorv.service.AgentService.start(appContext, "Working: boot self-diagnosis")
            try {
                val chosenMode = prefs.llmMode.first()
                val bootPid = prefs.cloudProviderId.first()
                    .let(::normalizeProviderId)
                val key = secrets.keyFor(bootPid)
                val choice = ModelChoice.fromId(prefs.localModelId.first())
                val bootSavedBase = prefs.cloudBaseUrl.first()
                val bootTaskModel = host.vorv.llm.provider.ProviderRegistry.normalizeSavedModel(
                    bootPid,
                    usableSavedModel(prefs.cloudCustomModel.first()),
                )
                val cloudBaseUrl = host.vorv.llm.provider.BrainTarget
                    .baseFor(bootSavedBase, bootPid)
                val customModel = host.vorv.llm.provider.BrainTarget
                    .modelFor(bootTaskModel, bootPid)
                val bootRoute = host.vorv.llm.provider.ProviderPool
                    .routesFor(bootPid, bootSavedBase, bootTaskModel, secrets.keys.value, includeKeyless = true)
                    .firstOrNull()
                val bootEffectivePid = bootRoute?.providerId ?: bootPid
                val bootProvider = host.vorv.llm.provider.ProviderRegistry
                    .byId(bootEffectivePid)
                    ?: host.vorv.llm.provider.ProviderRegistry
                        .byIdOrCustom(bootEffectivePid, bootRoute?.baseUrl ?: cloudBaseUrl)
                val bootFacts = brainFacts(_state.value).copy(
                    llmMode = chosenMode,
                    providerId = bootEffectivePid,
                    providerLabel = bootProvider.label,
                    keyPresent = bootRoute?.let { it.keyOptional || it.apiKey.isNotBlank() } ?: key.isNotBlank(),
                    keyReadError = null,
                    baseUrl = bootRoute?.baseUrl ?: cloudBaseUrl,
                    modelId = bootRoute?.modelId ?: host.vorv.llm.provider.BrainTarget
                        .resolveFor(bootSavedBase, customModel, bootPid).modelId,
                    localModelId = choice.id,
                    localDownloaded = ModelManager.isDownloaded(choice),
                )
                val resolved = BrainChoice.resolve(bootFacts)
                if (!resolved.usable) {
                    throw IllegalStateException(resolved.reason ?: resolved.notice ?: "no brain can answer yet")
                }
                val mode = resolved.mode
                if (mode != chosenMode) {
                    runCatching {
                        db.episodeDao().insert(
                            Episode(
                                kind = "lesson",
                                summary = "No cloud key — this task ran on the on-phone coder (${choice.id})",
                            )
                        )
                    }
                }
                val autoFallback = prefs.autoFallback.first()
                val wsUri = _state.value.workspaceUri.ifBlank { null }

                modelRepository.markBusy(true)
                val llm: Llm = modelRepository.activeEngine(
                    mode, key, choice, autoFallback, cloudBaseUrl, customModel,
                    providerFallbacks = providerFallbacks(cloudBaseUrl, customModel),
                    onFailover = ::recordProviderFailover,
                    router = router,
                )

                val result = kernel.run(
                    task.id, prompt, llm, wsUri,
                    confirm = { q -> needsHimThenAllowed(task.id, task.prompt, q) { requestConfirmation(q) } },
                    decide = { q -> needsHimThen(task.id, task.prompt, q) { consent.requestDecision(q) } },
                    decidePlan = { req ->
                        if (req.plan.complete) {
                            needsHimThen(task.id, task.prompt, req.message) { consent.request(req) }
                        } else {
                            consent.request(req)
                        }
                    },
                )

                val assistantMsg = ChatMessage(
                    role = "assistant",
                    content = result.answer,
                    citations = result.citations,
                    learnable = false,   // A-268: no user turn asked for this
                )
                _state.update {
                    it.copy(
                        messages = it.messages + assistantMsg,
                        busy = if (currentTaskJob === self) false else it.busy,
                        liveTrace = if (currentTaskJob === self) emptyList() else it.liveTrace,
                        liveStream = if (currentTaskJob === self) "" else it.liveStream,
                    )
                }
                persistChat(assistantMsg)
                db.taskDao().complete(task.id, result.answer.take(500), if (result.ok) "completed" else "failed")
                tellHim(task.id, task.prompt, result.ok, result.answer)
                val bootFinished = activeTaskState
                if (result.ok) {
                    runCatching { taskStateStore.clearCurrent() }
                    // #170: only a diagnosis that actually ran and answered may
                    // mark the evidence handled. A failed run left the raw-report
                    // dialog suppressed for a crash nobody investigated.
                    // markCrashHandled renames the newest report with a handled_
                    // prefix, and getLatestCrashLog skips those files.
                    (appContext as? VorvApplication)?.let { app ->
                        app.getLatestCrashLog()?.let(app::markCrashHandled)
                    }
                } else if (bootFinished != null) {
                    runCatching { taskStateStore.fail(bootFinished, lastAnswer = result.answer) }
                }
                // v0.8.0 — boot-diagnosis outcomes learn too (they are the
                // richest lessons: what crashed and what fixed it).
                runCatching {
                    val toolNames = db.toolCallDao().forTask(task.id).map { it.toolName }
                    memoryLearner.ingestOutcome(
                        task.prompt, result.ok, toolNames, result.iterations,
                    )
                }
                // (the handled mark lives in the result.ok branch above: #170)
            } catch (e: kotlinx.coroutines.CancellationException) {
                // STOP during boot diagnosis: the old code caught this as an
                // ordinary Exception, so the task was recorded as a failure no
                // one could explain and the cancelled coroutine then threw from
                // inside its own handler.
                val stoppedMsg = ChatMessage(
                    role = "assistant",
                    content = "Boot self-diagnosis stopped — you cancelled it. The crash reports are " +
                        "still on disk — send \"diagnose the crash\" to run it again.",
                    learnable = false,   // A-268: a boot note, not a turn
                )
                _state.update {
                    it.copy(
                        messages = it.messages + stoppedMsg,
                        busy = if (currentTaskJob === self) false else it.busy,
                        liveTrace = if (currentTaskJob === self) emptyList() else it.liveTrace,
                        liveStream = if (currentTaskJob === self) "" else it.liveStream,
                    )
                }
                persistChat(stoppedMsg)
                withContext(kotlinx.coroutines.NonCancellable) {
                    runCatching {
                        activeTaskState?.let {
                            taskStateStore.interrupt(it, lastAnswer = "Stopped by the user.")
                        }
                    }
                    runCatching { db.taskDao().fail(task.id, "stopped by user") }
                }
                throw e
            } catch (e: Exception) {
                val errMsg = ChatMessage(
                    role = "assistant",
                    content = "Boot self-diagnosis failed: ${e.message}. The crash reports are still " +
                        "on disk — send \"diagnose the crash\" to retry.",
                    learnable = false,   // A-268: a boot note, not a turn
                )
                _state.update {
                    it.copy(
                        messages = it.messages + errMsg,
                        busy = if (currentTaskJob === self) false else it.busy,
                        liveTrace = if (currentTaskJob === self) emptyList() else it.liveTrace,
                        liveStream = if (currentTaskJob === self) "" else it.liveStream,
                    )
                }
                persistChat(errMsg)
                runCatching {
                    activeTaskState?.let {
                        taskStateStore.fail(
                            it,
                            lastAnswer = "Error: ${e.message ?: e.javaClass.simpleName}",
                        )
                    }
                }
                runCatching { db.taskDao().fail(task.id, e.message ?: "unknown") }
                tellHimFailed(task.id, task.prompt, e.message)
            } catch (e: Throwable) {
                // 0.9.51: same fail-safe as send(): an Error must not leave the
                // boot-diagnosis row IN_PROGRESS.
                val why = "${e.javaClass.simpleName}: ${e.message ?: "no message"}"
                val errMsg = ChatMessage(
                    role = "assistant",
                    content = "Boot self-diagnosis failed: $why. The crash reports are still " +
                        "on disk — send \"diagnose the crash\" to retry.",
                    learnable = false,
                )
                _state.update {
                    it.copy(
                        messages = it.messages + errMsg,
                        busy = if (currentTaskJob === self) false else it.busy,
                        liveTrace = if (currentTaskJob === self) emptyList() else it.liveTrace,
                        liveStream = if (currentTaskJob === self) "" else it.liveStream,
                    )
                }
                persistChat(errMsg)
                try {
                    activeTaskState?.let { taskStateStore.fail(it, lastAnswer = "Error: $why") }
                } catch (t: Throwable) {
                    host.vorv.tools.Attempt.note("mark boot checkpoint failed", t)
                }
                try {
                    db.taskDao().fail(task.id, why)
                } catch (t: Throwable) {
                    host.vorv.tools.Attempt.note("mark boot task row failed", t)
                }
                tellHimFailed(task.id, task.prompt, why)
            } finally {
                if (currentTaskJob === self) {
                    currentTaskJob = null
                    activeTaskState = null
                    modelRepository.markBusy(false)
                    host.vorv.service.AgentService.stop(appContext)
                }
                refreshSessionGrants()
            }
        }
        return true
    }

    // ------------------------------------------------------- task details / full output

    /** Expand a task card and load its verifiable tool-call log (M-7 + acceptance test #8 UI). */
    fun toggleTaskDetails(taskId: String) {
        if (_state.value.expandedTaskId == taskId) {
            _state.update {
                it.copy(
                    expandedTaskId = null, toolCallsForTask = emptyList(),
                    toolCallsLoadedFor = null, toolCallsError = null,
                )
            }
            return
        }
        // A-91: the list is empty and untagged until THIS task's query returns.
        // The old code left the previous task's calls on screen for the length
        // of the query, and a query failure escaped the coroutine.
        _state.update {
            it.copy(
                expandedTaskId = taskId, toolCallsForTask = emptyList(),
                toolCallsLoadedFor = null, toolCallsError = null,
            )
        }
        viewModelScope.launch(Dispatchers.IO) {
            val result = try {
                Result.success(db.toolCallDao().forTask(taskId))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
            _state.update { s ->
                if (s.expandedTaskId != taskId) return@update s
                result.fold(
                    onSuccess = { calls ->
                        s.copy(toolCallsForTask = calls, toolCallsLoadedFor = taskId, toolCallsError = null)
                    },
                    onFailure = { e ->
                        s.copy(
                            toolCallsForTask = emptyList(), toolCallsLoadedFor = taskId,
                            toolCallsError = "Could not read this task's tool calls: " +
                                "${e.javaClass.simpleName}: ${e.message}",
                        )
                    },
                )
            }
        }
    }

    /** Load a persisted full tool output into the viewer dialog (M-7). */
    fun viewFullOutput(title: String, path: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val content = try {
                File(path).readText().take(200_000)
            } catch (e: Exception) {
                "(could not read output file: ${e.message})"
            }
            _state.update { it.copy(fullOutputView = FullOutputView(title, content)) }
        }
    }

    fun dismissFullOutput() {
        _state.update { it.copy(fullOutputView = null) }
    }

    // ------------------------------------------------------- memory / data

    /**
     * Teach Vorv a fact directly — stores as high-confidence memory.
     * Logged as a real ToolCall row so the verifiable log stays complete
     * (audit finding M-10).
     */
    fun teach(topic: String, content: String) {
        if (topic.isBlank() || content.isBlank()) return
        if (_state.value.teachRunning) return
        _state.update { it.copy(teachRunning = true, teachOk = null, teachNote = "") }
        viewModelScope.launch(Dispatchers.IO) {
            val t0 = System.currentTimeMillis()
            var ok = false
            var error: String? = null
            try {
                val tool = tools.firstOrNull { it.name == "memory_write" }
                if (tool == null) {
                    error = "memory storage is not available"
                } else {
                    val input = com.google.gson.JsonObject().apply {
                        addProperty("topic", topic)
                        addProperty("content", content)
                    }
                    val teachTaskId = "teach-${java.util.UUID.randomUUID()}"
                    val result = tool.run(
                        input,
                        host.vorv.tools.ToolContext(teachTaskId, 0, _state.value.workspaceUri)
                    )
                    ok = result.ok
                    error = result.error
                    try {
                        db.toolCallDao().insert(ToolCall(
                            taskId = teachTaskId,
                            iteration = 0,
                            toolName = "memory_write",
                            inputJson = input.toString(),
                            outputJson = result.output.take(2000),
                            exitCode = if (result.ok) 0 else 1,
                            durationMs = System.currentTimeMillis() - t0,
                            errorMessage = result.error,
                        ))
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // The memory row itself is already saved or failed; the
                        // result below reports the write, not the log row.
                    }
                    // #173: a lesson is only recorded when the write actually
                    // landed; a failed one is recorded as an error.
                    try {
                        if (result.ok) {
                            db.episodeDao().insert(Episode(kind = "lesson", summary = "User taught: $topic"))
                        } else {
                            db.episodeDao().insert(
                                Episode(
                                    kind = "error",
                                    summary = "Could not save what the owner taught about $topic — " +
                                        (result.error ?: "memory_write failed"),
                                ),
                            )
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // Same: never change a saved/failed write into the other.
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                _state.update { it.copy(teachRunning = false) }
                throw e
            } catch (e: Exception) {
                ok = false
                error = e.message ?: e.javaClass.simpleName
            }
            val note = if (ok) {
                "Saved \"$topic\"."
            } else {
                "Could not save \"$topic\": ${error ?: "memory_write failed"}"
            }
            _state.update {
                it.copy(
                    teachRunning = false,
                    teachOk = ok,
                    teachNote = note,
                    teachAttempt = it.teachAttempt + 1,
                )
            }
        }
    }

    /**
     * Clear ALL data (audit M-4 — now actually ALL of it): every table, every
     * scheduled reminder (WorkManager unique work + the registry), every
     * persisted tool output file, the trained brain with every generation, the
     * exported training ledgers, and the crash/watchdog diagnostics.
     * The API key is a SETTING, not agent data — it is kept, and the dialog
     * says so. The confirmation goes through the same consent bridge the
     * tools use.
     */
    fun clearAllData() {
        if (_state.value.busy) return
        // A GPU import is writing into files/brain right now. Deleting the tree
        // underneath it can leave the generation it is streaming behind, so the
        // wipe waits instead of claiming a total it cannot make.
        if (_state.value.brainImporting) {
            _state.update {
                it.copy(brainNote = "A GPU bundle is still being imported. Let it finish, then delete.")
            }
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(dataWipeNote = null) }
            // A-41: a Boolean could not tell a refusal from a dialog nobody
            // answered; the wipe simply vanished in both cases. Say which.
            val decision = consent.requestDecision(
                "Delete ALL Vorv data — every memory, task, tool-call log and skill stat, " +
                    "the trained brain and every generation, the training files you exported, " +
                    "all scheduled reminders, tool output files and crash diagnostics? " +
                    "This cannot be undone. Your API key and settings are KEPT " +
                    "(they are settings, not agent data)."
            )
            if (decision != host.vorv.agent.ConsentDecision.ALLOWED) {
                val note = when (decision) {
                    is host.vorv.agent.ConsentDecision.FAILED ->
                        "Nothing was deleted: the confirmation dialog failed " +
                            "(${decision.reason}), so no answer was recorded."
                    host.vorv.agent.ConsentDecision.NO_ANSWER ->
                        "Nothing was deleted: the confirmation timed out with no answer."
                    else ->
                        "Nothing was deleted: you declined the confirmation."
                }
                _state.update { it.copy(dataWipeNote = note) }
                return@launch
            }

            // #169: a queued or paused training run would recreate the brain
            // folder after the wipe, so it is stopped before the files go.
            runCatching { host.vorv.learn.TrainingWorker.cancelPending(appContext) }

            // 1. Cancel every registered reminder's WorkManager unique work.
            runCatching {
                val wm = androidx.work.WorkManager.getInstance(appContext)
                reminderRegistry.peek(null).forEach { wm.cancelUniqueWork(it.name) }
            }
            // 2. Clear the reminder registry preference itself.
            runCatching { prefs.setScheduledReminders("[]") }
            // 3. Recursively delete persisted tool outputs.
            runCatching { outputDir.deleteRecursively() }
            // 4. #169 — the trained brain, every generation and every exported
            //    ledger. The database half is step 6; this is the disk half.
            runCatching { DataWipe.wipeBrainAndExports(appContext) }
            // 5. #182 — purge crash logs, the healer's records, the watchdog's
            //    heartbeat, and the boot traces, crash counter and install id
            //    that used to survive the wipe.
            runCatching { DataWipe.wipeDiagnostics(appContext) }
            // 6. Wipe every table.
            runCatching { withContext(Dispatchers.IO) { db.clearAllTables() } }
            // A checkpoint names a task row that no longer exists; resuming it
            // after a total wipe would be impossible and misleading.
            runCatching { taskStateStore.clear() }
            // A-269: the ledger counts are not Room flows, so the wipe must
            // re-read them; otherwise "Train now" stays enabled on an empty
            // table. (#176: no pairing fields remain in memory — the prompt
            // travels on the message itself.)
            refreshLedgerCounts()
            // #169: the Brain screen must not keep showing the champion that
            // was just deleted. refreshBrain re-reads the now-missing folder
            // and reports an empty brain.
            refreshBrain()
            db.episodeDao().insert(Episode(kind = "boot", summary = "All data cleared by user"))
        }
    }

    override fun onCleared() {
        // M3 (code review, 2026-11): SessionGrants holds a lambda that
        // captures this ViewModel (and its whole object graph). Without this,
        // the LAST dead ViewModel stayed pinned until a future one happened
        // to overwrite the reference. Clear only what this instance installed
        // — a newer ViewModel's sink is never touched.
        if (SessionGrants.auditSink === installedAuditSink) {
            SessionGrants.auditSink = null
        }
        stopWatchdogTask?.cancel(false)
        stopWatchdogExecutor.shutdownNow()
        // Release native memory + the headless WebView (audit L-7).
        tools.filterIsInstance<BrowserAutomateTool>().forEach { it.destroy() }
        modelRepository.markBusy(false)
        // shutdown() is suspend — run it on the application scope, which
        // outlives the ViewModel.
        (appContext as? VorvApplication)?.appScope?.launch(Dispatchers.IO) {
            runCatching { modelRepository.shutdown() }
        }
        super.onCleared()
    }

    /**
     * 0.9.18 — the ONLY place "which brain" is decided. The header chip, the
     * send gate and Setup → Brain health all read this one answer, so a model
     * in prefs can never be labelled while the gate refuses it (screenshot 3).
     */
    private fun brainFacts(s: AgentState): BrainFacts {
        val choice = ModelChoice.fromId(s.selectedModelId)
        val base = host.vorv.llm.BrainState.facts.value
        val providerId = s.providerId.let(::normalizeProviderId)
        val savedBase = host.vorv.llm.provider.BrainTarget.baseFor(s.cloudBaseUrl, providerId)
        val savedModel = host.vorv.llm.provider.BrainTarget.modelFor(s.cloudCustomModel, providerId)
        // The first keyed route is the door the next request will really try.
        // It may be a different provider from the selected chip when only that
        // door has a key, so every label reads this same answer.
        val route = host.vorv.llm.provider.ProviderPool
            .routesFor(providerId, s.cloudBaseUrl, s.cloudCustomModel, secrets.keys.value, includeKeyless = true)
            .firstOrNull()
        val effectiveProviderId = route?.providerId ?: providerId
        val provider = host.vorv.llm.provider.ProviderRegistry.byId(effectiveProviderId)
            ?: host.vorv.llm.provider.ProviderRegistry
                .byIdOrCustom(effectiveProviderId, route?.baseUrl ?: savedBase)
        return base.copy(
            llmMode = s.llmMode,
            providerId = effectiveProviderId,
            providerLabel = provider.label,
            keyReadError = s.keyReadError,
            baseUrl = route?.baseUrl ?: savedBase,
            modelId = route?.modelId ?: savedModel,
            keyPresent = route?.let { it.keyOptional || it.apiKey.isNotBlank() } ?: secrets.keyFor(providerId).isNotBlank(),
            buildLabel = "v${host.vorv.BuildConfig.VERSION_NAME}+${host.vorv.BuildConfig.GIT_SHA}",
            localModelId = choice.id,
            localModelName = choice.displayName.substringBefore("(").trim(),
            localDownloaded = s.localModelReady,
            localExpectedBytes = choice.approxBytes,
            // #168: the bytes on disk are a measurement, never the catalogue's
            // approximate size. Nothing measured means nothing shown.
            localBytes = if (s.localModelReady) s.localBytesOnDisk else 0L,
        )
    }

    /** Applies the one resolution to the state: label, sentence, health rows. */
    private fun refresh(s: AgentState, choice: ModelChoice = ModelChoice.fromId(s.selectedModelId)): AgentState {
        val facts = brainFacts(s.copy(selectedModelId = choice.id))
        val r = BrainChoice.resolve(facts)
        // A-267: the facts emission that follows a failover must not put the
        // chosen provider's name back over the notice; only a new turn does.
        val labelled = s.withResolvedLlmLabel(r.label)
        val resolved = labelled.copy(
            resolvedMode = r.mode,
            engineSummary = BrainChoice.setupSummary(facts, r, labelled.currentLlmLabel, labelled.autoFallback),
        )
        return resolved.copy(
            brainChecks = BrainDoctor.diagnose(facts),
            brainReport = BrainDoctor.report(facts),
            cloudStatus = cloudStatusFor(resolved),
        )
    }

    /**
     * The plain pool line for Setup, built from the same health table the send
     * path uses — so the line cannot claim a door is free while a request is
     * being sent to another one.
     */
    internal fun cloudStatusFor(s: AgentState): String {
        val doors = host.vorv.llm.provider.ProviderRegistry.allDoors().map { p ->
            host.vorv.llm.provider.ProviderPool.Door(
                label = p.label,
                hasKey = !p.needsKey || secrets.keyFor(p.id).isNotBlank(),
                keyRefused = router.keyRefused(p.id),
                restingUntil = router.restingUntil(p.id),
            )
        }
        val current = if (s.resolvedMode == "local") s.currentLlmLabel else inUseLabel(s)
        return host.vorv.llm.provider.ProviderPool.statusText(
            current = current,
            doors = doors,
            switchesToday = router.switchesToday(),
            now = System.currentTimeMillis(),
        )
    }

    /** "Groq · qwen/qwen3.8-27b", or the door that actually answered. */
    private fun inUseLabel(s: AgentState): String? {
        s.failoverLabel?.let { return it.removeSuffix(" (cloud)") }
        val pid = s.providerId.let(::normalizeProviderId)
        val route = host.vorv.llm.provider.ProviderPool
            .routesFor(pid, s.cloudBaseUrl, s.cloudCustomModel, secrets.keys.value, includeKeyless = true)
            .firstOrNull()
        if (route != null) return route.label
        val p = host.vorv.llm.provider.ProviderRegistry.byId(pid) ?: return null
        val model = host.vorv.llm.provider.BrainTarget.modelFor(s.cloudCustomModel, pid)
        return if (model.isBlank()) p.label else "${p.label} · $model"
    }

    /**
     * Setup → INSTALL BUILD TOOLS. Downloads Debian's openjdk-17, aapt, zipalign
     * and apksigner (203 MB, sha256-checked) and unpacks them into the guest.
     * It reports every package as it lands, and says plainly if it stops.
     */
    fun installLinuxToolchain() {
        if (_state.value.toolchainInstalling) return
        _state.update { it.copy(toolchainInstalling = true, toolchainResult = null, toolchainProgress = null) }
        viewModelScope.launch(Dispatchers.IO) {
            val guest = linuxSystem
            // The whole install runs under a guard: a malformed plan or a
            // throw from the guest used to escape this coroutine and leave
            // toolchainInstalling = true with no result for the rest of the
            // process — "it says installing and never stops".
            try {
                val json = runCatching {
                    appContext.assets.open(host.vorv.linux.LinuxToolchain.ASSET).bufferedReader().use { it.readText() }
                }.getOrElse { missing ->
                    _state.update { s ->
                        s.copy(
                            toolchainInstalling = false,
                            toolchainResult = "FAILED — this build has no list of what to download "
                                + "(forge/linux/toolchain.json): ${missing.message}",
                        )
                    }
                    return@launch
                }
                // The unpacking runs inside the guest: dpkg-deb resolves Debian's link
                // chains against the guest's own root, which the app's filesystem view
                // cannot do (0.9.5 failed with ELOOP trying it from here).
                val toolchain = host.vorv.linux.LinuxToolchain(
                    rootfs = guest.rootfs,
                    runInGuest = { command ->
                        guest.run(command, timeoutMs = 10 * 60_000L, binds = emptyList(), workDir = "/")
                    },
                    rebuildNote = { guest.lastRebuildNote },
                )
                val plan = toolchain.plan(json)
                val outcome = toolchain.install(plan) { progress ->
                    _state.update { it.copy(toolchainProgress = progress.line()) }
                }
                val verdict = outcome.fold(
                    onSuccess = {
                        "ALL GOOD — javac and aapt are installed in the guest (${plan.size} packages)."
                    },
                    onFailure = { "FAILED — ${it.message}" },
                )
                _state.update {
                    it.copy(
                        toolchainInstalling = false,
                        toolchainProgress = null,
                        toolchainInstalled = host.vorv.linux.LinuxToolchain.looksInstalled(guest.rootfs),
                        toolchainResult = verdict,
                    )
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        toolchainInstalling = false,
                        toolchainProgress = null,
                        toolchainResult = "FAILED — the install stopped with an error before it could " +
                            "report a package: ${e.message ?: e.javaClass.simpleName}",
                    )
                }
            }
        }
    }

    companion object {
        /** 0.9.48: how long STOP waits before saying plainly it did not stop. */
        internal const val STOP_WATCHDOG_MS = 2_000L
        private const val RETENTION_DAYS = 30
        /**
         * Setup → TEST runs exactly this inside the guest: it answers whether
         * the Debian root filesystem boots, which release it is, and whether the
         * build tools have been installed yet.
         */
        internal const val PROBE_COMMAND =
            "uname -sr; cat /etc/debian_version 2>/dev/null; " +
                "if [ -x /usr/bin/javac ] && [ -x /usr/bin/aapt ]; then " +
                "echo \"build tools: installed\"; else echo \"build tools: not installed yet\"; fi"

        fun factory(
            db: VorvDatabase,
            prefs: VorvPrefs,
            secrets: SecretsStore,
            modelRepository: ModelRepository,
            ctx: Context,
        ) = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                AgentViewModel(db, prefs, secrets, modelRepository, ctx.applicationContext) as T
        }
    }
}

/**
 * A stored provider id that no longer exists lands on the default. Keeping
 * that orphan id would send its key to a different vendor's address, which
 * is the 401 the owner saw as "no key".
 */
private fun normalizeProviderId(raw: String): String =
    if (host.vorv.llm.provider.ProviderRegistry.byId(raw) == null) {
        host.vorv.llm.provider.ProviderRegistry.DEFAULT_ID
    } else raw

/**
 * #240: a model id the registry has removed cannot answer. Treating it as
 * blank lets the selected provider's own default take over instead of sending
 * the same dead id on every task.
 */
internal fun usableSavedModel(id: String): String =
    if (host.vorv.llm.provider.ProviderRegistry.isRemovedModelId(id)) "" else id
