package host.vorv

import android.app.Application
import android.content.ComponentCallbacks2
import android.os.Process
import android.util.Log
import androidx.work.Data
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import host.vorv.data.SecretsStore
import host.vorv.data.VorvDatabase
import host.vorv.data.VorvPrefs
import host.vorv.healer.CrashText
import host.vorv.llm.EngineRepository
import host.vorv.tools.Attempt
import host.vorv.watchdog.HotPatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.PrintWriter
import java.io.StringWriter

/**
 * Application-scoped wiring.
 *
 * AUDIT H-1 FIX — PROCESS GUARD: this Application class runs in EVERY
 * process of the app, including ":watchdog". The audited code ran the full
 * onCreate in the watchdog process too — DB init, model repo, and worst of
 * all the HEARTBEAT WRITER, which poisoned the very heartbeat the watchdog
 * uses to detect main-process death. Now:
 *   - the MAIN process runs the full initialization;
 *   - ":watchdog" (and any other non-main process) runs no app code and
 *     returns — the service lives on its own (#185: not even the crash
 *     handler, which would enqueue WorkManager work there).
 *   - heartbeats are written exclusively from the main process.
 *
 * AUDIT L-7 FIX — BOOT MARKER FIRST: BootTracer.start() (the separator +
 * BOOT_STARTED breadcrumb) is now the FIRST thing onCreate does, BEFORE the
 * hot-patch step. Previously the hotpatch breadcrumbs were appended to the
 * PREVIOUS boot's section, so a crash during hot-patching was
 * misclassified as a crash of the previous boot.
 *
 * PROBATION (correctness gate): when a previous-boot crash is detected at
 * startup, HotPatcher.quarantineIfCrashed rolls back any patch that
 * overrides the crashed class within its 72h probation window — a fix that
 * makes things worse undoes itself.
 */
class VorvApplication : Application() {

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    lateinit var db: VorvDatabase
        private set
    lateinit var prefs: VorvPrefs
        private set
    lateinit var secrets: SecretsStore
        private set
    lateinit var engineRepository: EngineRepository
        private set

    /**
     * True when safety mode is on: no AI engine work is started this boot.
     */
    @Volatile
    var safeMode = false
        private set

        /** Patches rolled back this boot by the probation gate (for the UI). */
    @Volatile
    var rolledBackPatches: List<String> = emptyList()

    /**
     * Did the session before this launch actually crash? Decided once, at boot,
     * from evidence — see [host.vorv.healer.DeathEvidence]. The crash dialog
     * reads this instead of asking "did the last boot finish?".
     */
    @Volatile
    var lastExitCrashed: Boolean = false
        private set

    /** What the evidence said, in one line (null when the last boot finished). */
    @Volatile
    var lastExitVerdict: String? = null
        private set

    /**
     * What Vorv already did about a proven crash this boot, in plain words
     * (null when nothing had to be done). See [host.vorv.healer.CrashRepair].
     */
    @Volatile
    var lastRepairSummary: String? = null
        private set

    /**
     * What is known about the previous session, in the one shape every part of
     * the app reads: the task row that was cut short, the chat, and the
     * model's own context. Null when the previous session ended normally and
     * there is nothing to say.
     *
     * Computed once, at boot, from [host.vorv.healer.DeathEvidence] — the
     * evidence, not the boot trace's last line, because a crash that happens
     * after the first frame leaves BOOT_COMPLETE behind.
     */
    @Volatile
    var bootCrashFacts: host.vorv.healer.CrashFacts? = null
        private set

    override fun onCreate() {
        // The watchdog process must not write the MAIN process's boot trace:
        // it starts seconds later, never writes BOOT_COMPLETE, and would become
        // the "previous boot" a crash report reads. It gets its own file.
        val watchdogProcess = isWatchdogProcess()
        val traceTag = if (watchdogProcess) "watchdog" else null

        // L-7: the boot marker must exist BEFORE any step that can crash —
        // including the crash handler install and the hot-patch load.
        BootTracer.start(this, traceTag)

        // L5 (code review, 2026-11): SECOND, not first — the boot marker
        // above must already exist so a crash in here is attributable to
        // THIS boot. The old comment claimed "first" and had drifted from
        // the code's actual (correct) order.
        // #185 — the watchdog process is deliberately free of app
        // initialization, and that includes the crash handler: the handler
        // enqueues CrashReportWorker work, which would initialize WorkManager
        // in a process that exists only to watch. The watchdog still writes
        // its own boot trace, so a death there is still attributable.
        if (!watchdogProcess) installCrashHandler()
        super.onCreate()

        if (watchdogProcess) {
            // H-1: the watchdog process gets NO app initialization. It must
            // not init Room/GenieX, and above all it must not write
            // heartbeats — that poisoned the crash detection for good.
            BootTracer.step(this, "watchdog_process_skip", "pid=${Process.myPid()}", traceTag)
            Log.i(TAG, "Watchdog process detected — application init skipped")
            return
        }

        // #189: a successful install hands the APK to the system installer and
        // leaves it in cache/selfupdate. Purge only files old enough that no
        // installer can still be reading them.
        appScope.launch { host.vorv.tools.purgeStaleApks(this@VorvApplication) }

        // Load verified, user-approved hot-patches BEFORE app code runs.
        // (Honest limitation: already-loaded classes can't be unloaded, so
        // a newly-registered patch only takes effect after a restart. The
        // watchdog orchestrates that restart.)
        BootTracer.step(this, "hotpatch_load_begin")
        val appliedPatches = runCatching { HotPatcher.loadPendingPatches(this) }
            .onFailure { BootTracer.step(this, "hotpatch_load_failed", it.message) }
            .getOrDefault(emptyList())
        BootTracer.step(this, "hotpatch_load_end", "applied=${appliedPatches.size}")

        BootTracer.step(this, "check_previous_boot")
        // A crash is claimed only when something independent says so
        // (Android's exit history, a Java report, or the watchdog). The old
        // rule treated every unfinished boot as a crash, so closing the app or
        // Android reclaiming memory produced "Vorv crashed last time" on the
        // next launch — a report about a session that never crashed.
        //
        // The gate used to be "the previous boot did not finish". That was
        // wrong in the direction that hurt the owner: BOOT_COMPLETE is written
        // when the FIRST FRAME is drawn, so a crash that happened later — the
        // only kind that matters, because that is when a task was running —
        // left a boot trace that ended with BOOT_COMPLETE and was never even
        // looked at. Vorv could crash all night and say nothing about it.
        // The evidence, not the trace's last line, decides now.
        val previousBootFinished = BootTracer.previousBootCompleted(this)
        // The evidence is read UNCONDITIONALLY and decides. The gate that used
        // to sit here ("only look if the previous boot did not finish") was
        // the bug: BOOT_COMPLETE is written when the FIRST FRAME is drawn, so
        // a crash that happened later — the only kind that matters, because
        // that is when a task was running — left a boot trace that looked
        // finished and was never even looked at. Vorv could crash all night
        // and say nothing about it.
        val plan = runCatching {
            host.vorv.healer.BootDeathDetection.detect(
                ctx = this,
                prevBootStart = BootTracer.previousBootStartEpoch(this),
                previousBootFinished = previousBootFinished,
            )
        }.getOrNull()
        lastExitCrashed = plan?.crashed == true
        // The verdict line is only published when there is something to say.
        // A session that ended normally has no verdict — publishing "Android
        // kept no exit record for it" on every ordinary launch would train the
        // owner to ignore the line that matters.
        lastExitVerdict = plan?.line
        if (lastExitCrashed) {
            val count = BootTracer.incrementCrashCount(this)
            BootTracer.step(this, "previous_boot_crashed", "count=$count evidence=${plan!!.verdict?.detail}")

            // Night session 2026-11-08 (screen recording 20:32 — "this time
            // no crash report or notification"): a native crash or process
            // kill fires NO Java handler, so CrashReportWorker writes
            // nothing and the crash is invisible to the user, the dialog,
            // the probation gate, and the agent. Before anything reads
            // crash evidence this boot, SYNTHESIZE a report from what does
            // exist — the previous boot's breadcrumbs and any watchdog
            // detection — so the crash is visible to every consumer with
            // one honest artifact that says what it is.
            BootTracer.step(this, "synthesize_native_report_begin")
            runCatching { synthesizeNativeCrashReportIfMissing() }
                .onFailure { BootTracer.step(this, "synthesize_native_report_failed", it.message) }
            BootTracer.step(this, "synthesize_native_report_end")

            // Probation gate: a patch that was followed by a crash in the
            // class it overrides, within 72h of applying, is rolled back.
            val crashedClass = runCatching {
                val latest = getLatestCrashLog()
                latest?.let { f ->
                    host.vorv.healer.CrashParser.extractCrashedClass(f.readText())
                        // No Java frame? Fall back to the breadcrumbs — the
                        // last step before death names the culprit class.
                        ?: host.vorv.healer.CrashParser.inferCrashedClassFromBootTrace(f.readText())
                }
            }.getOrNull()
            rolledBackPatches = runCatching {
                HotPatcher.quarantineIfCrashed(this, crashedClass)
            }.getOrDefault(emptyList())
            if (rolledBackPatches.isNotEmpty()) {
                BootTracer.step(this, "probation_rollback",
                    "patches=${rolledBackPatches.joinToString(",")}")
                Log.w(TAG, "Probation rollback applied: $rolledBackPatches")
            }

            if (count >= 2) {
                safeMode = true
                BootTracer.step(this, "SAFE_MODE_ENABLED", "skipping non-essential init")
            }

            // Evidence is in hand: do the repairs that need no judgement.
            // A crash report nobody acted on was the complaint; the probation
            // quarantine above already removed the patch that caused it, and
            // a death inside native init is not retried blindly on this boot.
            val repair = host.vorv.healer.CrashRepair.plan(
                prevTrace = BootTracer.readPreviousTrace(this),
                rolledBackPatches = rolledBackPatches,
            )
            lastRepairSummary = runCatching {
                host.vorv.healer.CrashRepair.record(this, plan.verdict!!, repair)
            }.getOrDefault(repair.actions.joinToString(" "))
            BootTracer.step(
                this,
                "crash_repair",
                "suppress_native=${repair.suppressNativeInit} actions=${repair.actions.size}",
            )
        } else if (previousBootFinished) {
            BootTracer.step(this, "previous_boot_ok")
        } else {
            // Nothing says it crashed: say exactly that, and take any stale
            // synthesized report out of the dialog's way (the file stays).
            BootTracer.step(this, "previous_exit_not_a_crash", plan?.verdict?.detail ?: "no evidence found")
            runCatching { retireSynthesizedReports() }
        }

        // The facts every other part of the app reads, so the task row, the
        // chat and the model's own context can never disagree about what
        // happened. Null when the previous session ended normally.
        bootCrashFacts = plan?.facts

        // Start the watchdog service in a separate process. It survives this
        // process's crashes and orchestrates clean restarts.
        //
        // M-6 (code review, 2026-11): on Android 8+ a BACKGROUND boot
        // (WorkManager waking the app for a reminder/crash report, not a
        // user tap) makes plain startService() throw IllegalStateException —
        // the old runCatching swallowed it and the watchdog silently never
        // started for that whole process lifetime. Now the failure falls
        // back to startForegroundService() with the promote flag: the
        // service briefly satisfies the foreground contract, demotes itself
        // and keeps watching (full protection on 8–11 background boots; on
        // 12+ without an FGS exemption the promote is refused and the next
        // interactive boot re-establishes the watchdog — MainActivity's
        // bindService creates the watchdog process whenever the UI opens).
        // The watchdog is never REMOVED to "fix" this — it is upgraded to
        // survive the exact boots it used to miss.
        BootTracer.step(this, "start_watchdog")
        runCatching {
            val intent = android.content.Intent(this, host.vorv.watchdog.WatchdogService::class.java)
            try {
                startService(intent)
            } catch (bg: IllegalStateException) {
                // Background-start restriction exists only on API 26+ —
                // being in this catch implies it, but guard explicitly for
                // lint and older devices that throw it spuriously.
                if (android.os.Build.VERSION.SDK_INT >= 26) {
                    BootTracer.step(this, "start_watchdog_bg", "retrying via foreground service")
                    val promoted = android.content.Intent(this, host.vorv.watchdog.WatchdogService::class.java)
                        .putExtra(host.vorv.watchdog.WatchdogService.EXTRA_FGS_PROMOTE, true)
                    startForegroundService(promoted)
                } else {
                    throw bg
                }
            }
        }.onFailure { BootTracer.step(this, "start_watchdog_bg_blocked", it.message) }

        // Write initial heartbeat — MAIN process only (H-1).
        host.vorv.watchdog.WatchdogService.writeHeartbeat(this, "app_oncreate")

        BootTracer.step(this, "init_prefs")
        prefs = VorvPrefs(this)
        BootTracer.step(this, "init_secrets")
        secrets = SecretsStore(this)
        BootTracer.step(this, "init_room_begin")
        db = androidx.room.Room.databaseBuilder(
            this,
            VorvDatabase::class.java,
            "vorv.db"
        )
            .addMigrations(*VorvDatabase.ALL_MIGRATIONS)
            .build()
        BootTracer.step(this, "init_room_end")
        // On-phone training was removed on 2026-12-25 by the owner's decision
        // (docs/RULES.md, training = KILL). Nothing is queued, so there is no
        // worker to drop here.
        BootTracer.step(this, "init_engine_repo")
        engineRepository = EngineRepository()

        // M6 (code review, 2026-11): track whether any activity is started —
        // the heartbeat backs off while the app sits in the background.
        registerActivityLifecycleCallbacks(foregroundTracker.lifecycleCallbacks())

        // Start a background heartbeat writer — keeps the watchdog informed
        // that this process is alive and which step it's on. Fast (5 s)
        // while the UI is visible, backed off (60 s) otherwise.
        startHeartbeatWriter()
    }

    /**
     * H-1: true when running in the ":watchdog" (or any non-main) process.
     * Application.getProcessName() is available from API 28; minSdk is 31.
     */
    private fun isWatchdogProcess(): Boolean =
        Application.getProcessName() != packageName

    /**
     * Background thread that writes a heartbeat at the FOREGROUND cadence
     * (5 s) or the BACKGROUND cadence (60 s — M6 backoff: no flash writes
     * every 5 s for the whole process lifetime while nothing is on screen).
     * The watchdog reads this to detect when this process has died (stale
     * heartbeat = crash); the written cadence line lets it adapt the stale
     * threshold, so the backoff can never read as a death. The sleep is
     * sliced (1 s) so a foreground/background flip changes the cadence
     * within a second — without ever writing faster than the current
     * cadence allows.
     */
    private var heartbeatThread: Thread? = null
    @Volatile private var heartbeatRunning = false

    /** M6: foreground/background state driving the heartbeat cadence. */
    private val foregroundTracker = ForegroundTracker()

    private fun startHeartbeatWriter() {
        heartbeatRunning = true
        heartbeatThread = Thread {
            while (heartbeatRunning) {
                try {
                    val cadence = host.vorv.watchdog.WatchdogService
                        .heartbeatIntervalMs(foregroundTracker.isForeground)
                    host.vorv.watchdog.WatchdogService.writeHeartbeat(this, "alive", cadence)
                    var remaining = cadence
                    while (remaining > 0 && heartbeatRunning) {
                        val slice = if (remaining < 1000) remaining else 1000
                        Thread.sleep(slice)
                        remaining -= slice
                        if (host.vorv.watchdog.WatchdogService
                                .heartbeatIntervalMs(foregroundTracker.isForeground) != cadence) break
                    }
                } catch (_: InterruptedException) {
                    break
                } catch (_: Exception) { /* keep going */ }
            }
        }.apply { isDaemon = true; name = "vorv-heartbeat" }
        heartbeatThread?.start()
    }

    /**
     * Global crash handler. For Java/Kotlin exceptions, enqueues a WorkManager
     * job that writes the full trace in a fresh process (survives this process
     * being killed). For native SIGSEGV, this handler doesn't fire — see
     * [BootTracer] breadcrumbs for that case.
     */
    private fun installCrashHandler() {
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            // FIRST, and synchronously: this handler runs in the process that
            // is about to be killed. WorkManager only queues work for later,
            // so relying on it alone is how the 2026-11-27 crash ended up with
            // Android's "uncaught Java exception" record and NO Java report:
            // no class, no message, no line anywhere on disk.
            val report = Attempt.of("write the crash report before the process exited") {
                writeCrashReportNow(thread, throwable)
            }
            // The worker stays as a second chance (fresh process, all the time
            // it needs) and skips its own write when the report above landed.
            Attempt.of("enqueue the crash report worker") {
                enqueueCrashReport(thread, throwable, report)
            }
            previousHandler?.uncaughtException(thread, throwable)
        }
    }

    /**
     * The one crash artifact that cannot be lost: written and flushed by the
     * dying process itself, before the default handler kills it.
     *
     * Deliberately small — the boot trace is capped at what a report embeds,
     * because this can be running while the heap is exhausted.
     */
    private fun writeCrashReportNow(thread: Thread, throwable: Throwable): java.io.File {
        val dir = java.io.File(getExternalFilesDir(null) ?: filesDir, "crash_logs")
        dir.mkdirs()
        val file = java.io.File(
            dir,
            "crash_java_${System.currentTimeMillis()}_pid${Process.myPid()}.txt",
        )
        val trace = Attempt.orDefault(
            what = "read the boot trace for the crash report",
            fallback = "(boot trace unavailable)",
        ) { BootTracer.readTrace(this).takeLast(BootTracer.EMBED_BYTES) }
        writeCrashReportFile(file, CrashText.format(thread.name, throwable, trace))
        Log.e(TAG, "crash report written before exit: ${file.absolutePath}")
        return file
    }

    private fun enqueueCrashReport(thread: Thread, throwable: Throwable, syncReport: java.io.File?) {
        val sw = StringWriter()
        val pw = PrintWriter(sw)
        throwable.printStackTrace(pw)

        val crashNumber = BootTracer.getCrashCount(this)
        val data = Data.Builder()
            .putString(CrashReportWorker.KEY_THREAD, thread.name)
            .putString(CrashReportWorker.KEY_EXCEPTION_CLASS, throwable.javaClass.name)
            .putString(CrashReportWorker.KEY_EXCEPTION_MESSAGE, throwable.message ?: "")
            .putString(CrashReportWorker.KEY_STACK_TRACE, sw.toString())
            .putInt(CrashReportWorker.KEY_CRASH_NUMBER, crashNumber)
            .apply { syncReport?.let { putString(CrashReportWorker.KEY_REPORT_PATH, it.absolutePath) } }
            .build()

        val request = OneTimeWorkRequestBuilder<CrashReportWorker>()
            .setInputData(data)
            .build()

        WorkManager.getInstance(this).enqueue(request)
        Log.e(TAG, "CrashReportWorker enqueued. Thread=${thread.name}, exception=${throwable.javaClass.name}")
    }

    /**
     * Returns the most recent crash evidence file, or null if none exists.
     *
     * Order of preference (night session 2026-11-08):
     *   1. newest report in crash_logs/ — a real Java crash log from
     *      CrashReportWorker, or a synthesized native-crash report;
     *   2. newest watchdog/crash_detected_*.txt — the watchdog's own
     *      detection (heartbeat + boot trace). This fallback catches the
     *      mid-session native crash: the app died after boot completed, the
     *      watchdog wrote its file and relaunched, the new boot "completed"
     *      cleanly — so nothing else would ever surface it.
     *
     * Called by [MainActivity] to display the crash on next launch, by the
     * probation gate, and indirectly by the agent's crash_logs tool.
     */
    fun getLatestCrashLog(): java.io.File? {
        val extDir = getExternalFilesDir(null)
        // The synchronous handler falls back to filesDir when external storage
        // is unavailable, so both locations are read here.
        val reports = listOfNotNull(extDir, filesDir).flatMap { base ->
            java.io.File(base, "crash_logs").listFiles()?.toList().orEmpty()
        }
        val newestReport = reports
            .filter { it.isFile && it.name.endsWith(".txt") && !it.name.startsWith("handled_") }
            .maxByOrNull { it.lastModified() }
        if (newestReport != null) return newestReport
        if (extDir == null) return null

        val wdDir = java.io.File(extDir, "watchdog")
        return wdDir.listFiles()
            ?.filter { it.isFile && it.name.startsWith("crash_detected") && it.name.endsWith(".txt") && !it.name.startsWith("handled_") }
            ?.maxByOrNull { it.lastModified() }
    }

    /**
     * Night session 2026-11-08: after the AGENT has taken a crash through
     * selfDiagnoseOnBoot and reported, rename the newest evidence file with
     * a `handled_` prefix — the raw-report dialog must not resurface a crash
     * the agent already investigated on a later boot. The file STAYS on disk
     * (evidence is never destroyed); the crash_logs tool still lists and
     * reads it; only getLatestCrashLog (dialog + probation gate) skips it.
     */
    /**
     * A synthesized report describes an unfinished boot as a crash. When this
     * boot found no evidence of a crash, that report must not be offered as
     * one again — it is renamed `handled_`, so it stays on disk as history but
     * leaves the dialog and the probation gate alone.
     */
    private fun retireSynthesizedReports() {
        val dir = java.io.File(getExternalFilesDir(null) ?: return, "crash_logs")
        dir.listFiles()
            ?.filter { it.isFile && it.name.startsWith("crash_synthesized_") }
            ?.forEach { f ->
                runCatching { f.renameTo(java.io.File(dir, "handled_${f.name}")) }
            }
    }

    fun markCrashHandled(file: java.io.File) {
        if (!file.isFile || file.name.startsWith("handled_")) return
        runCatching {
            val renamed = java.io.File(file.parentFile, "handled_${file.name}")
            file.renameTo(renamed)
        }
    }

    /**
     * A native crash (SIGSEGV in GenieX/NPU) or an external process kill
     * fires no Java handler — CrashReportWorker never runs, and the crash
     * used to leave NO artifact anywhere the app looks. This synthesizes
     * one from the evidence that DOES survive: the previous boot's
     * breadcrumb trace and the newest watchdog detection (if any).
     *
     * The report says plainly what it is — no Java stack exists — so the
     * crash dialog, the agent's crash_logs tool, and any future reader
     * know exactly how much to trust it.
     *
     * Rules: a REAL report from CrashReportWorker stays authoritative (a
     * Java crash wrote its own log moments before death — never duplicate
     * it). A previous SYNTHESIZED report is replaced by this boot's (crash
     * loops would otherwise stack synthesized files). Known edge, kept
     * honestly: a stale real report from an OLD crash also suppresses
     * synthesis — pre-existing behavior for the dialog, not made worse
     * here.
     */
    private fun synthesizeNativeCrashReportIfMissing() {
        val extDir = getExternalFilesDir(null) ?: return
        val crashDir = java.io.File(extDir, "crash_logs").apply { mkdirs() }

        val existing = crashDir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".txt") && !it.name.startsWith("handled_") }
            ?.maxByOrNull { it.lastModified() }

        if (existing != null && !existing.name.startsWith("crash_synthesized_")) {
            // A real Java crash report exists — it is authoritative for the
            // crash that produced it. Do not write a second version of the
            // same story.
            return
        }

        // Replace a stale synthesized report from an earlier crash-loop
        // iteration instead of stacking a new one on top.
        existing?.takeIf { it.name.startsWith("crash_synthesized_") }?.let {
            runCatching { it.delete() }
        }

        // REAL evidence first: Android records every exit of this app,
        // native crashes and ANRs included, and hands back the tombstone for
        // a debuggable build. Ask the OS before inventing an explanation from
        // breadcrumbs — the old builds only guessed, and their reports said
        // "unknown" for exactly that reason.
        val osHistory = host.vorv.healer.NativeCrashHistory.query(this)
        val real = osHistory.exits.firstOrNull { it.crashed }
        if (real != null) {
            val realFile = java.io.File(crashDir, "crash_native_${real.timestampMs}.txt")
            if (realFile.isFile) return // already written for this exit
            runCatching {
                existing?.takeIf { it.name.startsWith("crash_synthesized_") }?.delete()
                realFile.writeText(host.vorv.healer.NativeCrashHistory.format(real))
            }.onSuccess {
                BootTracer.step(this, "native_report_from_os", "file=${realFile.name} reason=${real.reasonName}")
                Log.w(TAG, "Real crash report from the OS: ${realFile.absolutePath}")
            }.onFailure {
                BootTracer.step(this, "native_report_from_os_failed", it.message)
            }
            if (realFile.isFile) return
        } else {
            // #47: "unreadable" must not be reported as "no record".
            BootTracer.step(
                this,
                "native_history_empty",
                osHistory.failure?.let { "exit history unreadable: $it" }
                    ?: "no crash in Android's exit history",
            )
        }

        val prevTrace = BootTracer.readPreviousTrace(this)
        val watchdogReport = java.io.File(extDir, "watchdog").listFiles()
            ?.filter { it.isFile && it.name.startsWith("crash_detected") && it.name.endsWith(".txt") }
            ?.maxByOrNull { it.lastModified() }

        val timestamp = java.text.SimpleDateFormat(
            "yyyy-MM-dd_HH-mm-ss-SSS", java.util.Locale.US
        ).format(java.util.Date())
        val outFile = java.io.File(crashDir, "crash_synthesized_${timestamp}_pid${android.os.Process.myPid()}.txt")

        val sb = StringBuilder()
        sb.appendLine("========================================")
        sb.appendLine("Vorv crash report (SYNTHESIZED — no Java stack trace)")
        sb.appendLine("========================================")
        sb.appendLine("Synthesized at: ${java.util.Date()}")
        sb.appendLine("What says this was a crash: " + (lastExitVerdict ?: "unknown"))
        sb.appendLine("Reason: the previous boot did not complete and it was ended by a")
        sb.appendLine("crash, but no Java crash report was written for it (a native crash")
        sb.appendLine("writes no Java log). This report is only produced when that")
        sb.appendLine("evidence exists — an unfinished boot on its own is not a crash.")
        sb.appendLine("There is NO exception class, NO stack trace, and NO line number")
        sb.appendLine("below — the breadcrumbs are all that survived. Treat any")
        sb.appendLine("diagnosis as inference, not fact.")
        sb.appendLine("========================================")
        sb.appendLine("Previous boot trace (breadcrumbs, last steps before death):")
        sb.appendLine("========================================")
        sb.appendLine(
            (prevTrace ?: "(no previous trace available)")
                .let { if (it.length > BootTracer.EMBED_BYTES) "…(older lines dropped)\n" + it.takeLast(BootTracer.EMBED_BYTES) else it }
        )
        sb.appendLine()
        if (watchdogReport != null && watchdogReport.isFile) {
            sb.appendLine("========================================")
            sb.appendLine("Watchdog detection (embedded verbatim, may repeat the trace):")
            sb.appendLine("========================================")
            sb.appendLine(
                runCatching { BootTracer.tailOf(watchdogReport, BootTracer.EMBED_BYTES) }
                    .getOrDefault("(watchdog report unreadable: path=${watchdogReport.name})")
            )
        } else {
            sb.appendLine("No watchdog detection on disk — the watchdog may have died too,")
            sb.appendLine("or the crash occurred before the watchdog registered the process.")
        }
        outFile.writeText(sb.toString())
        BootTracer.step(this, "native_report_synthesized", "file=${outFile.name}")
        Log.w(TAG, "Synthesized native-crash report: ${outFile.absolutePath}")
    }

    /**
     * Delete a crash log after the user has acknowledged/shared it.
     */
    fun clearCrashLog(file: java.io.File) {
        runCatching { file.delete() }
    }

    private companion object {
        const val TAG = "Vorv/Application"
    }
}

/**
 * Writes the dying process's crash report and syncs it to the device before
 * returning.
 *
 * `FileDescriptor.sync` "Force[s] all system buffers to synchronize with the
 * underlying device. This method returns after all modified data and
 * attributes of this FileDescriptor have been written to the relevant
 * device(s)" (Android `FileDescriptor`). `writeText` never syncs, so a kill
 * between the write and the kernel's next flush could leave the one report
 * that must survive empty or cut short.
 *
 * [sync] is a parameter so a test can prove the sync is on the path before
 * this returns; production always uses the real one.
 */
internal fun writeCrashReportFile(
    file: java.io.File,
    text: String,
    sync: (java.io.FileDescriptor) -> Unit = { it.sync() },
) {
    java.io.FileOutputStream(file).use { out ->
        out.write(text.toByteArray(Charsets.UTF_8))
        sync(out.fd)
    }
}
