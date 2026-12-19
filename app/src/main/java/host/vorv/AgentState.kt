package host.vorv

import host.vorv.data.entity.AgentTask
import host.vorv.data.entity.Episode
import host.vorv.data.entity.Skill
import host.vorv.data.entity.ToolCall
import host.vorv.kernel.TraceStep
import host.vorv.llm.BrainDoctor
import kotlinx.coroutines.CompletableDeferred

/**
 * One moment of Vorv, as the screens read it.
 *
 * ONE JOB: describe the app in immutable data — the chat, the tool calls, the
 * Setup facts, the dialog waiting for an answer. Nothing here opens a
 * database, calls a model or runs a tool; [AgentViewModel] fills these in.
 *
 * It lives in its own file (0.9.37) because these were 147 lines of a 2,417-line
 * ViewModel and not one of them needed the ViewModel to be understood.
 */
data class ChatMessage(
    val id: String = java.util.UUID.randomUUID().toString(),
    val role: String,                // "user" | "assistant"
    val content: String,
    val citations: List<host.vorv.tools.Citation> = emptyList(),
    val ts: Long = System.currentTimeMillis(),
    /**
     * A-268 — false for entries the app writes into the transcript rather than
     * a turn the owner asked for: busy echoes, canned hints and the boot
     * self-diagnosis notes. Such a message is shown and persisted, but it never
     * feeds the learning ledger's pairing state.
     */
    val learnable: Boolean = true,
    /**
     * #176 — the prompt this assistant turn answered. Carried by the message
     * itself, so the learning ledger pairs the two turns that actually belong
     * together instead of whichever user message was last in process memory.
     */
    val replyTo: String? = null,
)

/** A pending user-consent dialog raised by a tool (audit H-1/L-2/L-3). */
data class PendingConfirmation(
    val id: String,
    /**
     * The question. For a tool action this is ONLY the model's five plan lines
     * ([host.vorv.agent.ConsentPlan.block]); for a question the owner started
     * himself (data wipe) it is the plain question. The raw command is never
     * in here — it travels in [rawDetail].
     */
    val message: String,
    val response: CompletableDeferred<Boolean>,
    /**
     * v0.6.15: true only for SHELL consents — the dialog then offers the
     * third button "Allow all this session" (SessionGrants). Only ShellTool
     * and LinuxRunTool pass it; no other tool's dialog ever gets it.
     */
    val offerSessionGrant: Boolean = false,
    /** The model's five lines, when this question is about a tool action. */
    val plan: host.vorv.agent.ConsentPlan? = null,
    /** Label above the folded raw detail, e.g. "the exact command". */
    val rawLabel: String? = null,
    /** The raw command, code or file list — folded away by default. */
    val rawDetail: String? = null,
)

/** Full-output viewer state (audit M-7). */
data class FullOutputView(
    val title: String,
    val content: String,
)

data class AgentState(
    val screen: String = "chat",     // "chat" | "tasks" | "memory" | "tools" | "files" | "settings"
    val busy: Boolean = false,
    val messages: List<ChatMessage> = emptyList(),
    val liveTrace: List<TraceStep> = emptyList(),
    /** 0.9.49: model text arriving token by token for the live bubble. */
    val liveStream: String = "",
    val memoryCount: Int = 0,
    /** A direct "Teach Vorv" write is running; the button waits for it. */
    val teachRunning: Boolean = false,
    /** The last teach finished: true saved, false failed, null none yet. */
    val teachOk: Boolean? = null,
    /** Plain result of the last teach; failure keeps the typed fields. */
    val teachNote: String = "",
    /** Changes once per finished teach, so only that success clears the fields. */
    val teachAttempt: Int = 0,
    /** Step 9 — what the Brain screen shows: champion, generations, runs. */
    val brain: host.vorv.learn.BrainReport.View? = null,
    /** The running or last app build, in the five lines the owner reads. */
    val appBuild: host.vorv.appbuild.AppBuildCard? = null,
    /** A training run is going right now (read back from the run log). */
    val brainBusy: Boolean = false,
    /**
     * A-270 — a GPU bundle is being copied, unwrapped, graded and recorded.
     * Kept separate from [brainBusy]: that field is recomputed from the run
     * log on every refresh, which used to clear the only guard an import had.
     */
    val brainImporting: Boolean = false,
    /** The last thing the Brain screen did, in the owner's words. */
    val brainNote: String = "",
    /** A-88: a failed brain read has its own banner, so a success can clear it. */
    val brainReadError: String? = null,
    /** Step 7 — what the learning ledger actually holds, read from the table. */
    val ledgerRows: Int = 0,
    val ledgerExamples: Int = 0,
    val ledgerValRows: Int = 0,
    /** What the last export did, in the owner's words. Never a silent success. */
    val exportNote: String = "",
    val skillCount: Int = 0,
    /** Number of tools actually registered — the Setup text quotes this, not a
     *  remembered number (F-10: it said 17 while the registry held 24). */
    val toolCount: Int = 0,
    val recentTasks: List<AgentTask> = emptyList(),
    val skills: List<Skill> = emptyList(),
    val episodes: List<Episode> = emptyList(),
    val llmMode: String = "cloud",       // "local" | "cloud"
    val hasApiKey: Boolean = false,
    /** The results page web_search opens; a normal setting, no key. */
    val searchPageUrl: String = host.vorv.data.DEFAULT_SEARCH_PAGE,
    /** docs/RULES.md: notes found by meaning (on) or by words only (off). */
    val meaningRecall: Boolean = true,
    /** docs/RULES.md: a message when a task ends, even with the app closed. */
    val finishNotify: Boolean = true,
    /** Why the last search-page save was refused, in plain words. */
    val searchPageError: String? = null,
    /** 0.9.37 — a GitHub key is saved, so Vorv can push a change to its own code. */
    val hasGitHubToken: Boolean = false,
    /** 0.9.13 — a different provider's address; blank means the owner's default. */
    val cloudBaseUrl: String = "",
    /** 0.9.13 — that provider's model name; required when an address is set. */
    val cloudCustomModel: String = "",
    /** v0.7.0 — cloud→offline fallback armed (needs a downloaded local model). */
    val autoFallback: Boolean = true,
    /** v0.7.0 — key+model probe in flight (Setup screen). */
    val keyTesting: Boolean = false,
    /** v0.7.0 — verbatim result of the last key/model probe (Setup screen). */
    val keyTestResult: String? = null,
    val localModelReady: Boolean = false,
    /** #168: bytes measured on disk, never the catalogue's approximate size. */
    val localBytesOnDisk: Long = 0,
    val downloadingModel: Boolean = false,
    val downloadProgress: Int = 0,
    val selectedModelId: String = "omnicoder9b",
    val downloadedModelIds: Set<String> = emptySet(),
    val workspaceUri: String = "",
    /** Which provider the cloud brain uses ("" = [ProviderRegistry.DEFAULT_ID]). */
    val providerId: String = host.vorv.llm.provider.ProviderRegistry.DEFAULT_ID,
    /** 0.9.18 — model ids the provider itself listed; empty until refreshed. */
    val catalogIds: List<String> = emptyList(),
    /** What the refresh left out and why (e.g. GLM ids the owner does not use). */
    val catalogNote: String? = null,
    val catalogLoading: Boolean = false,
    /** 0.9.18 — why the model list could not be read. Shown, never swallowed. */
    val catalogError: String? = null,
    /** 0.9.18 — the encrypted key store itself failed; distinct from "no key". */
    val keyReadError: String? = null,
    /**
     * The plain line Setup shows about the pool: which door is in use, which
     * are resting and until when, and how many times Vorv moved doors today.
     * Built by [host.vorv.llm.provider.ProviderPool.statusText] — no jargon.
     */
    val cloudStatus: String = "",
    /** 0.9.18 — the same facts the send gate uses, shown in Setup → Brain health. */
    val brainChecks: List<BrainDoctor.Check> = emptyList(),
    /** 0.9.18 — the Copy-button text for Brain health. */
    val brainReport: String = "",
    val currentLlmLabel: String = host.vorv.llm.provider.BrainTarget.DEFAULT_MODEL + " (cloud)",
    /**
     * Which engine the next chat request will really use: "local" or "cloud".
     * Resolved once from the same facts as the send gate, so Setup and the
     * header cannot disagree.
     */
    val resolvedMode: String = "cloud",
    /**
     * The one plain sentence Setup shows under LLM Engine. Built from the same
     * resolution and label as [currentLlmLabel] and Brain health.
     */
    val engineSummary: String = "",
    /**
     * A-267 — the provider that answered after the chosen one did not. The
     * brain-facts refresh keeps this label instead of recomputing the chosen
     * provider's, and a new turn clears it, so the notice lives exactly as
     * long as the turn that produced it.
     */
    val failoverLabel: String? = null,
    /**
     * Setup-screen error message — when a download or model operation fails,
     * the error is surfaced here so the SettingsScreen can display it inline
     * below the affected model card. NEVER added to the chat message list.
     * Cleared on next successful operation or explicit user dismissal.
     */
    val setupError: String? = null,
    /** A-41: why a data wipe did not run — a refusal and a timeout differ. */
    val dataWipeNote: String? = null,
    /** Active consent dialog (one at a time; concurrent requests queue via the mutex). */
    val pendingConfirmation: PendingConfirmation? = null,
    /** The app carries the Linux payload (proot + Debian rootfs). */
    val linuxAvailable: Boolean = false,
    /** True when an x86_64 phone runs the ARM64 payload through ARM translation: proot cannot run there. */
    val linuxTranslationBlocked: Boolean = false,
    /** The guest filesystem has been unpacked and stamped. */
    val linuxProvisioned: Boolean = false,
    /** A Linux-system test is running (Setup tab). */
    val linuxTesting: Boolean = false,
    /** Verbatim result of the last Linux-system test (Setup tab). */
    val linuxTestResult: String? = null,
    /** What the payload check actually looked for, worded for the Setup card. */
    val linuxDiagnostics: String? = null,
    /** The Debian build tools are downloading/unpacking into the guest. */
    val toolchainInstalling: Boolean = false,
    /** One live line: "12/169 packages — 8.4 MB of 203.0 MB — fetching libc6". */
    val toolchainProgress: String? = null,
    /** javac and aapt really exist in the guest right now. */
    val toolchainInstalled: Boolean = false,
    /** Verbatim outcome of the last install attempt, shown as-is. */
    val toolchainResult: String? = null,
    /** The APK carries proot even if Android has not unpacked it (two different facts). */
    val linuxPayloadInApk: Boolean = false,
    /** The guest answered a command or was started in this app session. */
    val linuxRunning: Boolean = false,
    /** The guest's home on the phone, shown in Setup beside running/stopped. */
    val linuxHome: String? = null,
    /** A start is in flight: unpacking can take a few seconds on first use. */
    val linuxStarting: Boolean = false,
    /** A real command completed inside the guest this session (knowledge). */
    val shellVerifiedThisSession: Boolean = false,
    /** v0.6.17: the dead-shell circuit breaker is active (live in Setup). */
    val shellBlockedThisSession: Boolean = false,
    /** v0.6.15: the user granted all shell commands for this session. */
    val shellSessionGrant: Boolean = false,
    /** v0.6.15: commands run under the session grant (audit counter). */
    val shellAutoRunCount: Int = 0,
    /** Full-output dialog (audit M-7). */
    val fullOutputView: FullOutputView? = null,
    /** Tasks screen: which task's tool calls are expanded. */
    val expandedTaskId: String? = null,
    /** Tool calls for the expanded task. */
    val toolCallsForTask: List<ToolCall> = emptyList(),
    /** A-91: which task the list above belongs to; null until its query returns. */
    val toolCallsLoadedFor: String? = null,
    /** A-91: the query failed; the sentence is shown on that task's card. */
    val toolCallsError: String? = null,
)

/**
 * A-267 — the sentence the header shows after another provider answered. It is
 * built here, next to the state that keeps it, so the rule can be tested
 * without constructing [AgentViewModel].
 */
fun failoverNotice(answeredBy: String): String =
    "$answeredBy (cloud) — your chosen provider did not answer"

/**
 * A-267 — a brain-facts refresh recomputes the chosen provider's label, but it
 * must not write that label over [AgentState.failoverLabel]: the notice about
 * the provider that actually answered lasts for the rest of its turn, and only
 * a new turn clears the field.
 */
fun AgentState.withResolvedLlmLabel(resolvedLabel: String): AgentState =
    copy(currentLlmLabel = failoverLabel ?: resolvedLabel)

/**
 * A-88: a successful brain read clears the READ error only. `brainNote` also
 * carries live operation notes ("Training started…", an import result), which
 * a refresh must not erase.
 */
fun AgentState.brainReadSucceeded(): AgentState = copy(brainReadError = null)

fun AgentState.brainReadFailed(reason: String): AgentState = copy(brainReadError = reason)

/**
 * A-91: the calls to render on a task card. Null means "the query for THIS
 * task has not returned", so the screen cannot show the previous task's log
 * under the newly expanded one. A non-null list belongs to [taskId].
 */
fun AgentState.toolCallsForTask(taskId: String): List<ToolCall>? =
    toolCallsForTask.takeIf { toolCallsLoadedFor == taskId }

/**
 * A-270 — training and a GPU import are separate long operations, but they
 * must not overlap: both pick a generation path from the same run log, and
 * two imports would compute the same next id and stream into one `model.gguf`.
 * The Brain screen reads these two rules, so they can be tested without a
 * ViewModel or a device.
 */
val AgentState.canTrainBrain: Boolean
    get() = !brainBusy && !brainImporting && ledgerRows > 0

val AgentState.canImportBrainZip: Boolean
    get() = !brainBusy && !brainImporting
