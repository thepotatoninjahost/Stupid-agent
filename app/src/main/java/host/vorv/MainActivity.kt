package host.vorv

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.geniex.sdk.GenieXSdk
import host.vorv.healer.CrashParser
import host.vorv.healer.FixPlan
import host.vorv.healer.FixStep
import host.vorv.healer.HealRequest
import host.vorv.healer.PlanStore
import host.vorv.healer.consentText
import host.vorv.healer.HealerApi
import host.vorv.healer.HealingAgent
import host.vorv.healer.PatchProposal
import host.vorv.watchdog.PatchApprovalBroker
import host.vorv.watchdog.PatchConsent
import host.vorv.llm.ModelManager
import host.vorv.ui.VorvApp
import host.vorv.ui.theme.VorvTheme
import host.vorv.watchdog.PatchRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

class MainActivity : ComponentActivity() {

    private val notifPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            Log.i(TAG, "POST_NOTIFICATIONS granted=$granted")
        }

    /**
     * AUDIT H-1: MainActivity BINDS to the watchdog service and registers a
     * death token. When THIS process dies — crash, kill, native SIGSEGV — the
     * watchdog's linkToDeath recipient fires immediately. The audited code
     * never called bindService at all, so the documented binder-death signal
     * did not exist; stale heartbeats were the only (self-poisoned) signal.
     */
    /**
     * #177: the death token must stay strongly reachable for as long as the
     * connection lives. It used to be a local in onServiceConnected, so the
     * garbage collector could finalize it and release its binder node while
     * the main process was alive — the watchdog then saw "binder died" and
     * falsely recorded a crash. Holding it here keeps the node alive until
     * the activity is destroyed or the service disconnects.
     */
    private var watchdogDeathToken: Binder? = null

    private val watchdogConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            runCatching {
                // Register our death token via the binder protocol (code 1).
                val token = Binder()
                watchdogDeathToken = token
                val data = Parcel.obtain()
                val reply = Parcel.obtain()
                try {
                    data.writeStrongBinder(token)
                    service?.transact(1, data, reply, 0)
                } finally {
                    data.recycle()
                    reply.recycle()
                }
                Log.i(TAG, "Registered death token with the watchdog")
            }.onFailure {
                watchdogDeathToken = null
                Log.w(TAG, "Watchdog registration failed: ${it.message} — " +
                    "stale-heartbeat fallback remains active")
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            // The watchdog process died; Android will restart it (START_STICKY).
            watchdogDeathToken = null
            Log.w(TAG, "Watchdog service disconnected (it will restart)")
        }
    }

    /** A local binder object used as the death-registration token. */
    private class Binder : android.os.Binder()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        // The one place that can run the system's user-authentication prompt
        // for a patch approval (see PatchApprovalBroker / PatchConsent).
        PatchApprovalBroker.attach { statement -> confirmWithDeviceLock(statement) }

        val app = application as VorvApplication

        BootTracer.step(this, "mainactivity_oncreate_begin")

        // H-1: bind to the watchdog and register for binder-death detection.
        BootTracer.step(this, "bind_watchdog")
        runCatching {
            val intent = Intent(this, host.vorv.watchdog.WatchdogService::class.java)
            bindService(intent, watchdogConnection, Context.BIND_AUTO_CREATE)
        }.onFailure { BootTracer.step(this, "bind_watchdog_failed", it.message) }

        // A crash is only claimed when VorvApplication found evidence for it
        // (Android's exit history, a Java report, or the watchdog). An
        // unfinished boot that nothing says crashed is not a crash: the dialog
        // used to fire on a session that had simply been closed.
        val previousBootCrashed = app.lastExitCrashed
        val crashLogFile = if (previousBootCrashed) app.getLatestCrashLog() else null
        BootTracer.step(
            this,
            "crash_log_check",
            "found=${crashLogFile != null} evidence=${app.lastExitVerdict ?: "none"}",
        )

        // Read the previous boot's trace for the report body.
        val previousTrace = if (previousBootCrashed) BootTracer.readPreviousTrace(this) else null
        BootTracer.step(this, "prev_boot_status", "crashed=$previousBootCrashed")

        // Probation rollbacks from this boot's VorvApplication (patch gate).
        val rolledBack = app.rolledBackPatches

        // Clean up legacy model files. A device upgraded from v0.4.0 can hold a
        // multi-GB GGUF under filesDir/models and the recursive delete is one
        // blocking syscall per file, so it runs on a worker thread, never on
        // the one drawing the first frame (#178/A-1).
        lifecycleScope.launch(Dispatchers.IO) {
            BootTracer.step(this@MainActivity, "cleanup_legacy_models_begin")
            ModelManager.cleanupLegacyModelsDirOnBoot(applicationContext)
            BootTracer.step(this@MainActivity, "cleanup_legacy_models_end")
        }

        // Initialize GenieX SDK — skip it in safe mode, and skip it for one
        // boot when the previous launch died while it was starting (the
        // crash-repair pass decided that; without this the app crashes in the
        // same place forever).
        if (app.safeMode) {
            BootTracer.step(this, "geniex_init_SKIPPED", "safe mode")
            Log.w(TAG, "SAFE MODE: skipping GenieX init")
        } else if (app.suppressNativeThisBoot) {
            BootTracer.step(this, "geniex_init_SKIPPED", "crash repair: died mid-init last boot")
            Log.w(TAG, "CRASH REPAIR: skipping GenieX init for this boot")
        } else {
            BootTracer.step(this, "geniex_init_begin")
            GenieXSdk.getInstance().init(this, object : GenieXSdk.InitCallback {
                override fun onSuccess() {
                    BootTracer.step(this@MainActivity, "geniex_init_success")
                    Log.i(TAG, "GenieX SDK initialized")
                    lifecycleScope.launch(Dispatchers.IO) {
                        // Step 4: one gate, and a failure that is neither thrown
                        // away nor retried silently forever.
                        runCatching { ModelManager.ensureInit() }
                            .onFailure {
                                BootTracer.step(this@MainActivity, "geniex_modelmgr_init_failed", it.message)
                                Log.e(TAG, "GenieX ModelManager init failed: ${it.message}", it)
                            }
                            .onSuccess {
                                BootTracer.step(this@MainActivity, "geniex_modelmgr_init_ok")
                            }
                    }
                }
                override fun onFailure(reason: String) {
                    BootTracer.step(this@MainActivity, "geniex_init_failed", reason)
                    Log.e(TAG, "GenieX SDK init failed: $reason")
                }
            })
            BootTracer.step(this, "geniex_init_after_call")
        }

        // Ask for notification permission once.
        BootTracer.step(this, "notif_perm_check_begin")
        if (Build.VERSION.SDK_INT >= 33) {
            val granted = ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (granted) {
                lifecycleScope.launch { app.prefs.markNotifPermissionAsked() }
            } else {
                lifecycleScope.launch {
                    val asked = app.prefs.notifPermissionAsked.first()
                    if (!asked) {
                        app.prefs.markNotifPermissionAsked()
                        notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                }
            }
        }
        BootTracer.step(this, "notif_perm_check_end")

        // Debug-only Phase 4 head-to-head trigger (docs/PLAN-REASONING-CORE.md §12):
        // `adb shell am start -n host.vorv/.MainActivity --es run_reasoning_bench 1`
        // runs the device benchmark on the real configured cloud model and writes
        // filesDir/reasoning-bench.json (no keys, no release path).
        if (BuildConfig.DEBUG && intent?.getStringExtra("run_reasoning_bench") == "1") {
            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    app.secrets.awaitSeedForTest(10_000)
                    val pid = app.prefs.cloudProviderId.first()
                        .takeIf { host.vorv.llm.provider.ProviderRegistry.byId(it) != null }
                        ?: host.vorv.llm.provider.ProviderRegistry.DEFAULT_ID
                    val route = host.vorv.llm.provider.ProviderPool.routesFor(
                        pid,
                        app.prefs.cloudBaseUrl.first(),
                        app.prefs.cloudCustomModel.first(),
                        app.secrets.keys.value,
                    ).firstOrNull { it.apiKey.isNotBlank() && it.baseUrl.isNotBlank() && it.modelId.isNotBlank() }
                        ?: error("no keyed cloud route is configured")
                    val provider = host.vorv.llm.provider.ProviderRegistry.byId(route.providerId)
                    val cloud = host.vorv.llm.CloudLlm(
                        apiKey = route.apiKey,
                        baseUrl = route.baseUrl,
                        modelName = route.modelId,
                        provider = provider,
                    )
                    val bench = host.vorv.reason.ReasoningDeviceBench(applicationContext, cloud)
                    val report = bench.run()
                    bench.writeJson(report)
                    Log.i("Vorv/ReasonBench", "done: legacy=${report.legacy.correct}/${report.legacy.tasks} " +
                        "core=${report.core.correct}/${report.core.tasks} ${report.speedVerdict}")
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e("Vorv/ReasonBench", "failed: ${e.javaClass.simpleName}: ${e.message}")
                    host.vorv.tools.Attempt.of("writing the reasoning bench error") {
                        val clean = (e.message ?: e.javaClass.simpleName).replace("\"", "'").take(300)
                        java.io.File(filesDir, host.vorv.reason.ReasoningDeviceBench.FILE_NAME)
                            .writeText("{\"error\":\"$clean\"}")
                    }
                }
            }
        }

        BootTracer.step(this, "setcontent_begin")
        setContent {
            VorvTheme {
                val vm: AgentViewModel = viewModel(factory = AgentViewModel.factory(
                    app.db, app.prefs, app.secrets, app.modelRepository, applicationContext
                ))

                // Load crash log text for the dialog.
                var crashLogText by remember { mutableStateOf<String?>(null) }
                var crashDialogDismissed by remember { mutableStateOf(false) }
                LaunchedEffect(crashLogFile) {
                    crashLogFile?.let { file ->
                        withContext(Dispatchers.IO) {
                            runCatching { file.readText() }.onSuccess { crashLogText = it }
                        }
                    }
                }

                // Night session 2026-11-08 (screen recording 20:32): Vorv
                // gets its own crash reports FIRST. The old flow pushed the
                // raw report at the user and waited for a tap; the user's
                // contract is the reverse — "you're supposed to see the
                // crash report, not me; I see it when you're done fixing
                // it." On boot after a crash the agent now takes the job
                // directly: it reads crash_logs, diagnoses, and proposes a
                // self_fix patch if one applies. The dialog below stays as
                // the fallback (safe mode / engine not configured / busy).
                var agentHandlingCrash by remember { mutableStateOf(false) }
                LaunchedEffect(crashLogFile, previousBootCrashed) {
                    if (app.safeMode) return@LaunchedEffect
                    if (crashLogFile == null && !previousBootCrashed) return@LaunchedEffect
                    // Engine readiness (API key / model) loads async from
                    // prefs — give the VM a few seconds before falling back
                    // to the dialog.
                    repeat(5) {
                        if (vm.selfDiagnoseOnBoot(
                                hasJavaReport = crashLogFile != null,
                                bootTrace = previousTrace ?: "",
                                previousBootCrashed = previousBootCrashed,
                                rolledBackPatches = rolledBack,
                                repairSummary = app.lastRepairSummary,
                                evidenceDetail = app.lastExitVerdict,
                            )) {
                            agentHandlingCrash = true
                            return@LaunchedEffect
                        }
                        kotlinx.coroutines.delay(1000)
                    }
                }

                // Safe mode screen OR normal app
                if (app.safeMode) {
                    SafeModeScreen(
                        crashLogText = crashLogText,
                        previousTrace = previousTrace,
                        onCopy = {
                            val full = buildString {
                                crashLogText?.let { appendLine("=== CRASH LOG ==="); appendLine(it); appendLine() }
                                if (previousBootCrashed) {
                                    appendLine("=== PREVIOUS BOOT TRACE (crashed) ===")
                                    appendLine(previousTrace ?: "(none)")
                                }
                                appendLine("=== CURRENT BOOT TRACE ===")
                                appendLine(BootTracer.readTrace(this@MainActivity))
                            }
                            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            clipboard.setPrimaryClip(ClipData.newPlainText("vorv_diagnostics", full))
                            Toast.makeText(this@MainActivity, "Diagnostics copied to clipboard", Toast.LENGTH_LONG).show()
                        },
                        onRetryNormalBoot = {
                            BootTracer.clear(this@MainActivity)
                            // Kill the process so the user gets a fresh start
                            finishAffinity()
                            android.os.Process.killProcess(android.os.Process.myPid())
                        },
                    )
                } else {
                    VorvApp(vm = vm)

                    // Show crash dialog if the agent did NOT take over the
                    // diagnosis (fallback path), or report a probation
                    // rollback. #179: a crashed boot with no Java report —
                    // a native death leaves none — still explains itself.
                    val fallbackCrashText = crashFallbackText(
                        previousBootCrashed = previousBootCrashed,
                        crashLogText = crashLogText,
                        previousTrace = previousTrace,
                        verdict = app.lastExitVerdict,
                    )
                    if (fallbackCrashText != null && !agentHandlingCrash && !crashDialogDismissed) {
                        CrashLogDialog(
                            crashText = fallbackCrashText,
                            rolledBackPatches = rolledBack,
                            repairSummary = app.lastRepairSummary,
                            onCopy = {
                                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                clipboard.setPrimaryClip(ClipData.newPlainText("vorv_crash_log", fallbackCrashText))
                                Toast.makeText(this, "Crash log copied to clipboard", Toast.LENGTH_SHORT).show()
                            },
                            onAnalyze = { analyzeCrash(crashLogText ?: "", previousTrace ?: "") },
                            // L6 (code review, 2026-11): the dialog no longer
                            // passes a fake empty bootTrace — it has no trace of
                            // its own, and the real one is right here in scope.
                            onSelfRepair = {
                                attemptSelfRepair(
                                    crashText = crashLogText ?: "",
                                    bootTrace = previousTrace ?: "",
                                    onPlanConsent = { plan -> requestPlanConsent(plan) },
                                    onDone = { ok, message, canRestart ->
                                        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                                    },
                                )
                            },
                            onDismiss = {
                                crashLogFile?.let { app.clearCrashLog(it) }
                                crashLogText = null
                                crashDialogDismissed = true
                            },
                        )
                    }
                }
            }
        }
        BootTracer.step(this, "setcontent_end")

        // #181 — a boot is complete when the first frame is actually drawn.
        // setContent only schedules the first composition; completing here
        // counted a crash in that first frame as a successful boot and reset
        // the crash counter that enables safe mode.
        BootTracer.completeOnFirstFrame(window.decorView)
    }

    /**
     * docs/RULES.md: a finish notice is for when he is NOT looking. MainActivity
     * is the only screen, so its start/stop is the whole answer.
     */
    override fun onStart() {
        super.onStart()
        host.vorv.service.AppVisibility.visible = true
    }

    override fun onStop() {
        host.vorv.service.AppVisibility.visible = false
        super.onStop()
    }

    override fun onDestroy() {
        PatchApprovalBroker.detach()
        runCatching { unbindService(watchdogConnection) }
        watchdogDeathToken = null
        super.onDestroy()
    }

    // ================================================================
    // On-device repair (audits H-4, M-8, C-2; strongest-model per v0.6.9)
    // ================================================================

    /**
     * The plan consent dialog: the plan, before any patch exists.
     *
     * The owner's rule (2026-11): "I sign off on the plan, and then it does
     * what the plan says" — this dialog approves the plan. The device's own
     * signature for each patch is a separate step ([requestPatchConsent]) and
     * cannot be produced by app code. The plan shows every class it will
     * change and what changes in each, BEFORE any code is generated (so there
     * is no SHA-256 yet; the hash is recorded when the patch is signed and
     * checked again at load).
     *
     * The body SCROLLS and the text is SELECTABLE (audit N-I4) at any length.
     */
    private suspend fun requestPlanConsent(plan: FixPlan): Boolean =
        showConsentDialog(
            title = "Approve this repair plan?",
            message = plan.consentText(),
            positiveLabel = "Approve plan",
        )

    /**
     * The per-patch consent: the plan was approved, but the device must still
     * sign this exact patch. An in-app "yes" is app code and can be skipped;
     * only the signature from the device's own prompt is accepted by the
     * healer (PatchConsent / PatchApprovalBroker).
     */
    private suspend fun requestPatchConsent(proposal: PatchProposal): String? {
        if (!explainPatchAndAsk(proposal)) return null
        // Approval is not an app-level "yes": the phone itself must verify the
        // user (fingerprint / face / PIN) and sign this exact patch. See
        // PatchConsent — the app can draw a dialog, but it cannot produce this
        // signature without the user present.
        val statement = PatchConsent.statement(
            proposal.patchId, proposal.targetClass, proposal.sha256)
        return PatchApprovalBroker.request(statement)
    }

    /** The explanatory dialog. Yes here only opens the device prompt. */
    private suspend fun explainPatchAndAsk(proposal: PatchProposal): Boolean =
        showConsentDialog(
            title = "Apply self-repair patch?",
            message = buildPatchConsentMessage(proposal),
            positiveLabel = "Approve",
        )

    /**
     * #180 — one dialog path for both consents.
     *
     * If the caller is cancelled while the dialog is up, the dialog is
     * dismissed and its waiter completed before the cancellation is rethrown.
     * Before this, the dialog stayed on screen answering a coroutine that no
     * longer existed, and `runCatching` swallowed the cancellation itself.
     * The abandoned flag closes the other half of the race: if the posted
     * dialog has not run yet when cancellation lands, it is never shown.
     */
    private suspend fun showConsentDialog(
        title: String,
        message: String,
        positiveLabel: String,
    ): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        val dialog = java.util.concurrent.atomic.AtomicReference<android.app.AlertDialog?>()
        val abandoned = java.util.concurrent.atomic.AtomicBoolean(false)
        runOnUiThread {
            val pad = (16 * resources.displayMetrics.density).toInt()
            val body = android.widget.TextView(this).apply {
                text = message
                textSize = 13f
                setTextIsSelectable(true)
                setPadding(pad, pad, pad, pad)
            }
            val scroll = android.widget.ScrollView(this).apply { addView(body) }
            val built = android.app.AlertDialog.Builder(this)
                .setTitle(title)
                .setView(scroll)
                .setPositiveButton(positiveLabel) { _, _ -> deferred.complete(true) }
                .setNegativeButton("Deny") { _, _ -> deferred.complete(false) }
                .setOnCancelListener { deferred.complete(false) }
                .create()
            dialog.set(built)
            if (abandoned.get()) built.dismiss() else built.show()
        }
        try {
            return deferred.await()
        } catch (e: kotlinx.coroutines.CancellationException) {
            abandoned.set(true)
            withContext(kotlinx.coroutines.NonCancellable) {
                runOnUiThread { dialog.get()?.dismiss() }
                deferred.complete(false)
            }
            throw e
        }
    }

    /**
     * The system's own confirmation: it authenticates the user and hands back
     * the signature, which is the only thing the healer accepts as approval.
     * Every failure path returns null — no lock screen, no biometrics enrolled
     * and no PIN set, prompt cancelled, or the system refused.
     */
    private suspend fun confirmWithDeviceLock(statement: String): String? {
        if (!PatchConsent.hasDeviceLock(this)) {
            Toast.makeText(
                this,
                "Set a screen lock (PIN, pattern, password or fingerprint) first — " +
                    "a self-repair patch can only be approved by the phone itself.",
                Toast.LENGTH_LONG,
            ).show()
            return null
        }
        return withContext(Dispatchers.Main) {
            kotlinx.coroutines.suspendCancellableCoroutine { cont ->
                val signature = PatchConsent.newSignature(this@MainActivity)
                if (signature == null) {
                    if (cont.isActive) cont.resume(null)
                    return@suspendCancellableCoroutine
                }
                val executor = ContextCompat.getMainExecutor(this@MainActivity)
                val shownId = statement.substringAfter('|').substringBefore('|')
                val prompt = android.hardware.biometrics.BiometricPrompt.Builder(this@MainActivity)
                    .setTitle("Approve this self-repair")
                    .setSubtitle("Signing \"yes\" for patch " + shownId)
                    .setAllowedAuthenticators(
                        android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_STRONG or
                            android.hardware.biometrics.BiometricManager.Authenticators.DEVICE_CREDENTIAL,
                    )
                    .build()
                val cancel = android.os.CancellationSignal()
                cont.invokeOnCancellation {
                    try {
                        cancel.cancel()
                    } catch (t: Throwable) {
                        android.util.Log.w("Vorv/Consent", "prompt cancel failed: ${t.message}", t)
                    }
                }
                prompt.authenticate(
                    android.hardware.biometrics.BiometricPrompt.CryptoObject(signature),
                    cancel,
                    executor,
                    object : android.hardware.biometrics.BiometricPrompt.AuthenticationCallback() {
                        override fun onAuthenticationSucceeded(
                            result: android.hardware.biometrics.BiometricPrompt.AuthenticationResult,
                        ) {
                            val sig = result.cryptoObject?.signature
                            // The patch text is what gets signed, so the
                            // approval means this patch and no other.
                            val token = sig?.let { PatchConsent.encode(it, statement) }
                            if (cont.isActive) cont.resume(token)
                        }

                        override fun onAuthenticationError(code: Int, message: CharSequence) {
                            if (cont.isActive) cont.resume(null)
                        }
                    },
                )
            }
        }
    }

    /**
     * On-device crash ANALYSIS (audit H-4): runs the healer in THIS (main)
     * process, on explicit user request, and writes a diagnostic bundle.
     * It never compiles or applies anything — the output is a report for the
     * user. The watchdog no longer runs the LLM itself (audit M-8).
     */
    private fun analyzeCrash(crashText: String, bootTrace: String) {
        if (crashText.isBlank()) return
        val app = application as VorvApplication
        if (app.safeMode) {
            Toast.makeText(this, "Safe mode — GenieX is not initialized, analysis unavailable.", Toast.LENGTH_LONG).show()
            return
        }
        // N-L8 (VRA-2026-1103): refuse when a chat task is running — the
        // repair builds its own native engine; running it next to the
        // task's engine doubles NPU memory for no benefit.
        if (app.modelRepository.busy) {
            Toast.makeText(this, "A task is running — wait for it to finish before on-device analysis.", Toast.LENGTH_LONG).show()
            return
        }
        Toast.makeText(this, "Analyzing crash on-device…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                // Analysis runs on the on-device model, when it is downloaded.
                val repairModel = ModelManager.bestRepairModel()
                if (repairModel == null) {
                    toastMain("No coder model is downloaded — analysis needs one (Setup tab).")
                    return@launch
                }
                // M-3 (code review, 2026-11): engine acquisition through the
                // repository — single H-4 ledger, and REUSE of the resident
                // engine when it already is the strongest repair model (no
                // second native instance on the NPU).
                val handle = app.modelRepository.acquireRepairEngine()
                val repairLlm = handle.llm
                if (repairLlm == null) {
                    toastMain("No coder model is downloaded — analysis needs one (Setup tab).")
                    return@launch
                }
                val bundle = try {
                    healAgent(repairLlm).produceDiagnosticBundle(crashText, bootTrace)
                } finally {
                    if (handle.owned) repairLlm.release()
                }
                toastMain("Analysis saved to ${bundle.bundleDir.absolutePath}")
            } catch (e: Exception) {
                Log.e(TAG, "crash analysis failed: ${e.message}", e)
                toastMain("Analysis failed: ${e.message}")
            }
        }
    }

    /**
     * Construct the healer through [PatchRegistry] FIRST (a verified
     * patch may override the healer itself — the heal-the-healer case),
     * falling back to the original on any failure. Dispatched as
     * [HealerApi] — the shared interface a patched healer can actually
     * be used through.
     */
    private fun healAgent(llm: host.vorv.llm.Llm): HealerApi =
        PatchRegistry.create(
            HealerApi::class.java,
            HealingAgent::class.java.name,
            applicationContext, llm,
        ) ?: HealingAgent(applicationContext, llm)

    /**
     * SELF-REPAIR (audits C-2, H-4, M-8; strongest model per v0.6.9):
     * a crash repair is a ONE-STEP PLAN. The plan names the crashed class
     * before any code exists, [onPlanConsent] puts that plan in the user's
     * hands ONCE, and the heal then runs with the plan's class as its only
     * permitted target. Each patch still needs the device's own signature
     * ([requestPatchConsent]) — plan approval alone is not a token the healer
     * accepts. Runs in the MAIN process only; the watchdog stays LLM-free
     * (M-8).
     */
    private fun attemptSelfRepair(
        crashText: String,
        bootTrace: String,
        onPlanConsent: suspend (FixPlan) -> Boolean,
        onDone: (ok: Boolean, message: String, canRestart: Boolean) -> Unit,
    ): Job {
        val app = application as VorvApplication
        return lifecycleScope.launch(Dispatchers.IO) {
            try {
                if (app.safeMode) {
                    onDone(false, "Safe mode is active — GenieX is not initialized, " +
                        "self-repair unavailable. Use 'Retry normal boot' first.", false)
                    return@launch
                }
                // N-L8 (VRA-2026-1103): refuse while a chat task is running —
                // the repair engine plus the task engine would be two native
                // GenieX instances on the NPU at once.
                if (app.modelRepository.busy) {
                    onDone(false, "A task is running — wait for it to finish before " +
                        "self-repair. Nothing was changed.", false)
                    return@launch
                }
                // Local on-device coder model first, else the configured cloud
                // provider chain (for example NVIDIA). Refuse only when no
                // model of any kind can be reached.
                val localModel = host.vorv.healer.RepairModelResolver.localRepairModelOrNull()
                val cloudRoutes = host.vorv.healer.RepairModelResolver.cloudRoutes(
                    app.prefs, app.secrets,
                )
                if (localModel == null && cloudRoutes.isEmpty()) {
                    onDone(false, host.vorv.healer.RepairModelResolver.NO_MODEL_MESSAGE, false)
                    return@launch
                }
                val workspaceUri = app.prefs.workspaceUri.first()
                if (workspaceUri.isBlank()) {
                    onDone(false, "No workspace granted. The compile round-trips through " +
                        "the workspace folder (Files tab) — grant one on primary local " +
                        "storage and try again. Nothing was changed.", false)
                    return@launch
                }

                // The plan: which class changes, decided BEFORE any code is
                // written. A patch can only ever load into one of the
                // dispatchable classes, so a crash anywhere else is not
                // repairable at all — say that instead of generating a patch
                // that could never run.
                val crashed = CrashParser.extractCrashedClass(crashText)
                if (crashed == null) {
                    onDone(false, "The crash log does not name a class, so there is no class " +
                        "a patch could be written for. Nothing was changed.", false)
                    return@launch
                }
                if (!PatchRegistry.isPatchableClass(crashed)) {
                    onDone(false, "The crash is in $crashed, which is not one of the " +
                        "${PatchRegistry.DISPATCH_BASES.size} classes a patch can load into " +
                        "(the agent tools, host.vorv.kernel.CognitiveKernel, " +
                        "host.vorv.healer.HealingAgent). A patch there would compile but never " +
                        "run, so none was written. Nothing was changed.", false)
                    return@launch
                }
                val plan = FixPlan(
                    id = PlanStore.newId(),
                    title = "Repair the crash in ${crashed.substringAfterLast('.')}",
                    problem = "Vorv crashed in $crashed. Stack trace:\n" + crashText.take(1200),
                    steps = listOf(
                        FixStep(
                            index = 1,
                            targetClass = crashed,
                            change = "Fix the bug that made $crashed crash, keeping its " +
                                "complete public API.",
                        ),
                    ),
                )
                if (PlanStore.save(applicationContext, plan) == null) {
                    onDone(false, "Could not write the plan to storage — nothing was run.", false)
                    return@launch
                }
                if (!onPlanConsent(plan)) {
                    val notRecorded = PlanStore.requireDecision(
                        applicationContext, plan.id, approved = false,
                        note = "owner denied the plan",
                    )
                    onDone(
                        false,
                        notRecorded ?: ("You DENIED plan ${plan.id} — nothing was generated " +
                            "and nothing was changed."),
                        false,
                    )
                    return@launch
                }
                val notApproved = PlanStore.requireDecision(applicationContext, plan.id, approved = true)
                if (notApproved != null) {
                    onDone(false, notApproved, false)
                    return@launch
                }

                // M-3 (code review, 2026-11): local engine acquisition goes
                // through the repository (single H-4 ledger, REUSE of the
                // resident engine); a cloud-only setup uses the provider
                // chain through the same resolver as self_fix.
                val resolved = host.vorv.healer.RepairModelResolver.resolve(
                    context = applicationContext,
                    prefs = app.prefs,
                    secrets = app.secrets,
                    localModel = localModel,
                )
                if (resolved == null) {
                    onDone(false, host.vorv.healer.RepairModelResolver.NO_MODEL_MESSAGE, false)
                    return@launch
                }
                val repairLlm = resolved.llm
                val result = try {
                    // allowedTargets keeps the heal inside the approved plan;
                    // the device still signs each patch (requestPatchConsent),
                    // because an in-app "yes" is not a verifiable token.
                    healAgent(repairLlm).modify(
                        HealRequest(
                            problem = "Vorv crashed. Fix the bug that caused this crash.\n" +
                                "Stack trace:\n" + crashText.take(20_000) +
                                (if (bootTrace.isNotBlank()) {
                                    "\nBoot breadcrumbs before the crash:\n" +
                                        bootTrace.take(20_000)
                                } else {
                                    ""
                                }),
                            diagnostics = crashText.take(20_000),
                            targetClass = crashed,
                            patchIdPrefix = "heal",
                            allowedTargets = plan.targetClasses,
                        ),
                        workspaceUri,
                    ) { proposal -> requestPatchConsent(proposal) }
                } finally {
                    resolved.ownedLocal?.release()
                }
                PlanStore.recordStep(
                    applicationContext, plan.id, 1,
                    if (result.success) "patched" else "failed", result.patchId, result.error,
                )

                if (result.success) {
                    // Say only what the healer actually reported. The runtime
                    // gates (signature, hash, version, consent) run at the NEXT
                    // start — claiming they had already passed was untrue.
                    val surface = if (result.surfaceVerified) {
                        "The patched class matched the original's public surface and " +
                            "changed its method body."
                    } else {
                        "The patched class was NOT fully verified against the original's public " +
                            "surface and method body — if it differs, the next start will refuse " +
                            "it and say why."
                    }
                    onDone(
                        true,
                        "Patch ${result.patchId} for ${result.targetClass} was generated " +
                            "with ${resolved.label.substringBefore("(").trim()} and " +
                            "approved by you. $surface Signature, hash, version and consent are " +
                            "checked at the next start; if any fails, the patch will not load " +
                            "and the boot trace will name the reason. Restart to try it.",
                        true,
                    )
                } else {
                    onDone(
                        false,
                        "Plan ${plan.id} stopped at step 1 — no patch was applied. " +
                            "Self-repair did not produce an applicable patch " +
                            "(attempts: ${result.attempts}): ${result.error ?: "unknown error"}",
                        false,
                    )
                }
            } catch (e: Exception) {
                Log.e(TAG, "self-repair failed: ${e.message}", e)
                onDone(false, "Self-repair failed: ${e.message}", false)
            }
        }
    }

    private fun toastMain(message: String) {
        runOnUiThread { Toast.makeText(this, message, Toast.LENGTH_LONG).show() }
    }

    companion object {
        private const val TAG = "Vorv/MainActivity"

        /**
         * The per-patch dialog text (audit C-2). The full SHA-256 is shown,
         * never a prefix: the owner can copy it and check it independently.
         */
        internal fun buildPatchConsentMessage(p: PatchProposal): String = buildString {
            appendLine("Vorv wants to apply a self-repair patch:")
            appendLine("• Class: ${p.targetClass}")
            appendLine("• Patch: ${p.patchId}")
            appendLine("• SHA-256: ${p.sha256}")
            appendLine("• Verified: ${if (p.surfaceVerified) "full public API kept" else "NOT verified"}")
            appendLine()
            appendLine(p.description)
            appendLine()
            append("APPROVE = the patched class replaces the original at the next app start. ")
            append("DENY = nothing changes. A crash in the patched class within 72h rolls it back automatically.")
        }
    }
}

/**
 * Safe mode screen — shown when the app has crashed 2+ times on launch.
 * Skips GenieX/normal UI and shows diagnostics + Copy + Retry buttons.
 */
@Composable
private fun SafeModeScreen(
    crashLogText: String?,
    previousTrace: String?,
    onCopy: () -> Unit,
    onRetryNormalBoot: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            Text(
                text = "Vorv Safe Mode",
                style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.error,
            )
            Text(
                text = "The app crashed on launch 2+ times. GenieX (the AI engine) " +
                    "has been skipped so you can access diagnostics. Copy the text " +
                    "below and send it to the developer.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 8.dp, bottom = 16.dp),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(onClick = onCopy, modifier = Modifier.weight(1f)) {
                    Text("Copy diagnostics")
                }
                OutlinedButton(
                    onClick = onRetryNormalBoot,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Retry normal boot")
                }
            }

            Text(
                text = "Crash log:",
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.padding(top = 16.dp, bottom = 4.dp),
            )
            Text(
                text = crashLogText ?: "(no Java crash log — the crash may be native)",
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .padding(8.dp),
            )

            if (previousTrace != null) {
                Text(
                    text = "Previous boot trace (breadcrumbs):",
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.padding(top = 16.dp, bottom = 4.dp),
                )
                Text(
                    text = previousTrace,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .padding(8.dp),
                )
            }

            Text(
                text = "Current boot trace:",
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.padding(top = 16.dp, bottom = 4.dp),
            )
            val ctx = LocalContext.current
            Text(
                text = BootTracer.readTrace(ctx),
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .padding(8.dp),
            )
        }
    }
}

@Composable
private fun CrashLogDialog(
    crashText: String,
    rolledBackPatches: List<String>,
    repairSummary: String? = null,
    onCopy: () -> Unit,
    onAnalyze: () -> Unit,
    onSelfRepair: () -> Unit,
    onDismiss: () -> Unit,
) {
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = MaterialTheme.shapes.large,
            tonalElevation = 6.dp,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = "Vorv crashed last time",
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.error,
                )
                if (rolledBackPatches.isNotEmpty()) {
                    Text(
                        text = "Rolled back by the probation gate: " +
                            "${rolledBackPatches.joinToString()} — a patch was followed " +
                            "by a crash in the class it overrides.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
                if (!repairSummary.isNullOrBlank()) {
                    Text(
                        text = "Done automatically: $repairSummary",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
                Text(
                    text = "Copy the log for a report, analyze it on-device, or let " +
                        "Vorv attempt a self-repair patch (you approve the result).",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp, bottom = 12.dp),
                )

                // The log area is CAPPED: a crash log is hundreds of lines, and
                // an uncapped LazyColumn inside this Column eats the whole
                // dialog, pushing Analyze / Self-repair / Copy / Dismiss off
                // the screen.
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 280.dp)
                        .padding(bottom = 12.dp),
                ) {
                    items(crashText.split("\n")) { line ->
                        Text(
                            text = line,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(onClick = onAnalyze, modifier = Modifier.weight(1f)) {
                        Text("Analyze")
                    }
                    Button(
                        onClick = onSelfRepair,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Self-repair")
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(onClick = onDismiss) {
                        Text("Dismiss")
                    }
                    Button(
                        onClick = onCopy,
                        modifier = Modifier.padding(start = 8.dp),
                    ) {
                        Text("Copy")
                    }
                }
            }
        }
    }
}

/**
 * #179: the body of the fallback crash dialog, or null when there is no crash
 * to explain.
 *
 * The dialog used to be gated on the report text, so a boot the watchdog
 * flagged as crashed with no Java report — exactly what a native death (JNI,
 * WebView or the Linux guest) leaves behind — showed the owner nothing at
 * all. Once the previous boot is known to have crashed, the dialog always
 * explains it: the report when one exists, otherwise the evidence the app
 * does have.
 */
internal fun crashFallbackText(
    previousBootCrashed: Boolean,
    crashLogText: String?,
    previousTrace: String?,
    verdict: String?,
): String? {
    if (!previousBootCrashed) return null
    if (!crashLogText.isNullOrBlank()) return crashLogText
    return buildString {
        appendLine("Vorv stopped unexpectedly, before it could write a Java crash report.")
        appendLine("That is what a native crash looks like (JNI, WebView or the Linux guest).")
        verdict?.takeIf { it.isNotBlank() }?.let { appendLine("Evidence: $it") }
        previousTrace?.takeIf { it.isNotBlank() }?.let {
            appendLine()
            appendLine("Previous boot trace (last breadcrumbs):")
            appendLine(it)
        }
    }.trimEnd()
}
