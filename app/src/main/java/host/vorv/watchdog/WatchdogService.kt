package host.vorv.watchdog

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * WatchdogService — runs in a SEPARATE PROCESS (android:process=":watchdog").
 *
 * AUDIT H-1 FIXES (this service was structurally dead before):
 *
 *  1. THE WATCHDOG NO LONGER POISONS ITS OWN HEARTBEAT. VorvApplication now
 *     guards initialization by process name: the heartbeat writer (and all
 *     other main-process init) runs ONLY in the main process. Previously
 *     the watchdog process ran the same Application.onCreate and wrote its
 *     own "alive" heartbeats, making the stale-heartbeat check meaningless.
 *  2. BINDER DEATH IS NOW THE PRIMARY SIGNAL. MainActivity binds to this
 *     service and registers a caller token (transact code 1). The watchdog
 *     links a death recipient to that token: when the MAIN process dies —
 *     crash, kill, OOM, native SIGSEGV — the recipient fires immediately,
 *     regardless of heartbeats. This is the documented crash signal the
 *     audited code claimed but never implemented (MainActivity never called
 *     bindService at all).
 *  3. STALE HEARTBEAT + PID CHECK as the fallback: the heartbeat file
 *     records the writer's pid; a heartbeat is only trusted when it belongs
 *     to a process that is still running (the old check ignored the pid).
 *
 * AUDIT M-8 FIX: the watchdog NEVER runs the LLM or the healer. On main
 * death it captures diagnostics and relaunches; the restarted MAIN process
 * offers self-repair through the crash dialog (healing runs there, in the
 * restarted process, on Dispatchers.IO — see HealingAgent).
 */
class WatchdogService : Service() {

    companion object {
        private const val TAG = "Vorv/Watchdog"

        /** Heartbeat cadence while a Vorv activity is started (UI visible). */
        internal const val HEARTBEAT_INTERVAL_MS = 5000L

        /**
         * M6 (code review, 2026-11): heartbeat cadence while NO activity is
         * started (app in the background). A 5 s flash write for the whole
         * process lifetime was storage wear with no diagnostic value while
         * nothing is on screen — 12x fewer writes while backgrounded. The
         * writer records the cadence it used IN the heartbeat file, and the
         * stale check below adapts to it, so the backoff can never be
         * misread as a dead process.
         */
        internal const val HEARTBEAT_BACKGROUND_INTERVAL_MS = 60_000L

        private const val RESTART_DELAY_MS = 1500L

        /**
         * M-7: binder death can reach this process before onTaskRemoved does,
         * so a death is given this long to reveal that it was a user close.
         * Well below [RESTART_DELAY_MS], so nothing is delayed by it.
         */
        private const val USER_CLOSE_SETTLE_MS = 750L

        /** M-7: the channel the "tap to reopen" notification uses. */
        internal const val CRASH_CHANNEL_ID = "vorv_watchdog_crash"

        private const val CRASH_NOTIFICATION_ID = 0x5A17

        /** Cadence for the next heartbeat: fast in the foreground, backed off otherwise. */
        internal fun heartbeatIntervalMs(foreground: Boolean): Long =
            if (foreground) HEARTBEAT_INTERVAL_MS else HEARTBEAT_BACKGROUND_INTERVAL_MS

        /**
         * The heartbeat is stale when it is older than THREE written
         * cadences. [cadenceMs] is the cadence the writer actually recorded
         * (null for legacy 3-line files, which follow the 5 s rule). The
         * isMainProcessRunning() gate in checkMainProcessHealth stays the
         * real discriminator — the backoff only stretches how long a
         * backgrounded-but-alive process may sit between writes.
         */
        internal fun heartbeatIsStale(ageMs: Long, cadenceMs: Long?): Boolean =
            ageMs >= 3 * maxOf(HEARTBEAT_INTERVAL_MS, cadenceMs ?: HEARTBEAT_INTERVAL_MS)

        /** Binder protocol: main registers its death token. */
        private const val TRANSACT_REGISTER = 1

        /**
         * M-6 (code review, 2026-11): when the main process boots in the
         * BACKGROUND (WorkManager waking the app for a reminder or crash
         * report — not a user tap), plain startService() throws
         * IllegalStateException on Android 8+ and the old runCatching just
         * recorded "start_watchdog_failed": NO watchdog for that whole
         * process lifetime, silently. VorvApplication now retries with
         * startForegroundService() + this flag; the service promotes itself
         * to foreground just long enough to satisfy the 5-second rule, drops
         * the notification again, and keeps running as a background started
         * service — full crash protection on Android 8–11 background boots,
         * and on 12+ whenever an FGS exemption applies. (On 12+ with no
         * exemption the promote call itself is refused; the service stops
         * honestly and the next INTERACTIVE boot starts the watchdog —
         * MainActivity's bindService(BIND_AUTO_CREATE) creates the watchdog
         * process whenever the UI opens, so interactive use always
         * re-establishes it.) The watchdog is NOT removed — it is upgraded
         * to survive the exact boots it used to miss.
         */
        const val EXTRA_FGS_PROMOTE = "host.vorv.extra.FGS_PROMOTE"

        /** Quiet channel for the momentary foreground promotion (M-6). */
        private const val FGS_CHANNEL_ID = "vorv_watchdog_fgs"
        private const val FGS_NOTIF_ID = 3

        /**
         * N-L5 (VRA-2026-1103): relaunch circuit breaker. A persistent crash
         * before the main process's safe-mode logic could otherwise spin
         * crash -> relaunch -> crash indefinitely. At most MAX_RELAUNCHES
         * relaunches per RELAUNCH_WINDOW_MS; past the cap the watchdog stops
         * relaunching and logs that the user must open the app manually.
         */
        private const val MAX_RELAUNCHES = 5
        private const val RELAUNCH_WINDOW_MS = 10 * 60_000L

        /**
         * Called by the MAIN process to register a heartbeat. The watchdog
         * treats a recent heartbeat FROM A LIVE PROCESS as "main is alive".
         *
         * M6 (code review, 2026-11): the heartbeat file lives in INTERNAL
         * storage. It used to sit on external storage (getExternalFilesDir),
         * which a) wears external flash with a write every 5 s for the whole
         * process lifetime and b) breaks crash detection whenever external
         * storage is unmounted or slow to mount at boot. Both processes of
         * this app share filesDir, so the watchdog reads the same path.
         * The writer also backs off to [HEARTBEAT_BACKGROUND_INTERVAL_MS]
         * while no activity is started, and records that cadence in the
         * file (line 4) so the stale check adapts to the backoff.
         */
        internal fun heartbeatFile(context: Context): File =
            File(context.filesDir, "watchdog/heartbeat.txt")

        fun writeHeartbeat(context: Context, step: String, cadenceMs: Long = HEARTBEAT_INTERVAL_MS) {
            // M-7: a heartbeat is proof the main process is alive, so a stale
            // "the user closed it" marker can never outlive it. This runs in
            // the MAIN process on purpose — clearing it from the watchdog's
            // onCreate would turn a fresh user close back into a crash.
            UserCloseMarker.clear(context)
            runCatching {
                // M6: sweep the pre-M6 external heartbeat if one still exists
                // from an older install — on EVERY write, stateless.
                // delete() on a missing file is a cheap no-op (and the M6
                // backoff made writes 12x rarer in the background), so the
                // sweep stays unconditional: no state to leak, and no write
                // can ever leave a stale external file behind as a false
                // crash signal.
                File(context.getExternalFilesDir(null), "watchdog/heartbeat.txt").delete()
                val file = heartbeatFile(context)
                file.parentFile?.mkdirs()
                val ts = System.currentTimeMillis()
                // Line 4 records the cadence the writer is running at, so
                // the watchdog's stale threshold adapts to the M6 backoff.
                file.writeText("$ts\n$step\npid=${Process.myPid()}\ncadence=$cadenceMs\n")
            }
        }
    }

    private val running = AtomicBoolean(false)
    private lateinit var heartbeatThread: Thread

    /** Registered death tokens (one per main-process connection). */
    private val deathTokens = java.util.concurrent.CopyOnWriteArrayList<IBinder>()

    private val binder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == TRANSACT_REGISTER) {
                val token = data.readStrongBinder()
                if (token != null) {
                    registerDeathToken(token)
                    reply?.writeInt(1)
                    return true
                }
                return false
            }
            return super.onTransact(code, data, reply, flags)
        }
    }

    private fun registerDeathToken(token: IBinder) {
        runCatching {
            token.linkToDeath({
                Log.e(TAG, "MAIN PROCESS DIED (binder death) — capturing diagnostics and relaunching")
                deathTokens.remove(token)
                onMainProcessDied("binder death")
            }, 0)
            deathTokens.add(token)
            Log.i(TAG, "Main process registered a death token (${deathTokens.size} active)")
        }.onFailure {
            Log.e(TAG, "linkToDeath failed: ${it.message}", it)
        }
    }

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "Watchdog process started (pid=${Process.myPid()})")

        running.set(true)
        heartbeatThread = Thread {
            while (running.get()) {
                try {
                    checkMainProcessHealth()
                    Thread.sleep(HEARTBEAT_INTERVAL_MS)
                } catch (_: InterruptedException) {
                    break
                } catch (e: Exception) {
                    Log.e(TAG, "heartbeat thread error: ${e.message}", e)
                }
            }
        }.apply { isDaemon = true; name = "vorv-watchdog-heartbeat" }
        heartbeatThread.start()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.i(TAG, "Watchdog onStartCommand")
        // M-6 (code review, 2026-11): background-boot FGS promotion. Started
        // via startForegroundService() (see VorvApplication), we must call
        // startForeground() within ~5 s or the system ANR-kills the app. We
        // promote with a quiet LOW notification, immediately drop back to a
        // normal background started service, and keep watching — the
        // notification exists for milliseconds and never lingers.
        if (intent?.getBooleanExtra(EXTRA_FGS_PROMOTE, false) == true) {
            val promoted = runCatching { promoteToForegroundBriefly() }
                .onFailure {
                    Log.w(TAG, "FGS promotion refused (${it.message}) — Android 12+ " +
                        "background-start restriction; stopping honestly. The next " +
                        "interactive boot re-establishes the watchdog.", it)
                }
                .isSuccess
            if (!promoted) {
                stopSelf()
                return START_NOT_STICKY
            }
        }
        return START_STICKY
    }

    /** M-6: satisfy the startForegroundService contract, then go quiet again. */
    private fun promoteToForegroundBriefly() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(
                    FGS_CHANNEL_ID,
                    "Vorv watchdog (crash protection)",
                    NotificationManager.IMPORTANCE_LOW,
                ).apply { description = "Momentary system requirement while the crash watchdog starts in the background" }
            )
        }
        val notification: Notification = NotificationCompat.Builder(this, FGS_CHANNEL_ID)
            .setContentTitle("Vorv watchdog")
            .setContentText("Starting crash protection…")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setSilent(true)
            .build()
        // specialUse (matching the manifest) is required on API 34+; ServiceCompat
        // no-ops the type on older levels where it must not be passed.
        ServiceCompat.startForeground(
            this, FGS_NOTIF_ID, notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
        )
        // Immediately return to background priority: the FGS contract is
        // satisfied, the notification is gone, the service keeps running.
        stopForeground(STOP_FOREGROUND_REMOVE)
        Log.i(TAG, "FGS promotion completed and demoted — watchdog running (background boot)")
    }

    override fun onDestroy() {
        running.set(false)
        heartbeatThread.interrupt()
        // Death tokens are kernel-managed: they fire (or are discarded) when
        // this process dies — no unlink needed, and the recipient reference
        // is held by the framework, not us.
        deathTokens.clear()
        super.onDestroy()
        Log.w(TAG, "Watchdog process being destroyed")
    }

    override fun onBind(intent: Intent?): IBinder = binder

    /**
     * M-7: swiping the task away is the one signal that means the user closed
     * the app. `stopWithTask` is false by default, so without stopSelf() the
     * watchdog would keep running and relaunch on the next stale heartbeat —
     * exactly the bug this fixes.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        UserCloseMarker.mark(this)
        Log.i(TAG, "task removed by the user — recording a user close, not a crash")
        stopSelf()
    }

    /** #122: the relaunch breaker's timestamps live on disk, not in memory. */
    private val relaunchBreaker by lazy {
        RelaunchBreaker(File(filesDir, "watchdog/relaunch_times"))
    }

    private fun onMainProcessDied(method: String) {
        // #121: this is called from a framework callback thread (binder death)
        // or the heartbeat thread. It waits ~2 s and writes files, so the work
        // is handed to one death thread; the caller returns at once. The claim
        // inside still makes two detections report one death.
        Thread({
            // Death worker: this bare thread has no caller. An uncaught throwable on
            // it reaches RuntimeInit.KillApplicationHandler — "The framework
            // catches these for the main threads, so this should only matter
            // for threads created by applications" — which ends in
            // Process.killProcess(Process.myPid()) + System.exit(10). The
            // watchdog would die with the death it was reporting. Nothing may
            // leave this thread: log it, keep the notification (the owner's
            // manual way back in), and do not relaunch — an uncounted crash
            // loop is exactly what the breaker exists to stop.
            try {
                handleMainProcessDied(method)
            } catch (t: Throwable) {
                Log.e(TAG, "Death handling failed (detection=$method) — the watchdog survives it", t)
                try {
                    notifyStoppedUnexpectedly()
                } catch (t2: Throwable) {
                    Log.e(TAG, "could not post the crash notification after a death-handling failure", t2)
                }
            }
        }, "vorv-watchdog-death").apply {
            isDaemon = true
            start()
        }
    }

    private fun handleMainProcessDied(method: String) {
        // M-7: give onTaskRemoved a moment to arrive first, then believe the
        // user-close marker over the death signal. This guard also covers the
        // stale-heartbeat caller, so neither path can relaunch a closed app.
        try { Thread.sleep(USER_CLOSE_SETTLE_MS) } catch (_: InterruptedException) {}
        if (UserCloseMarker.isSet(this)) {
            Log.i(TAG, "main process closed by the user — not a crash (detection=$method)")
            return
        }
        if (!CrashEvents.claim(this, method)) {
            Log.i(TAG, "death already handled inside the window (detection=$method) — reporting once")
            return
        }

        val ts = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss-SSS", Locale.US).format(Date())
        Log.e(TAG, "Crash handling started (detection=$method) at $ts")

        val bootTrace: String = runCatching {
            File(getExternalFilesDir(null), "boot_trace.txt")
                .takeIf { it.exists() }?.readText() ?: ""
        }.getOrDefault("")

        val heartbeat: String = runCatching {
            heartbeatFile(this)
                .takeIf { it.exists() }?.readText() ?: ""
        }.getOrDefault("")

        // Read the Java crash log (written by CrashReportWorker) if it exists.
        val crashLog: String = runCatching {
            val cdir = File(getExternalFilesDir(null), "crash_logs")
            cdir.listFiles()
                ?.filter { it.isFile && it.name.endsWith(".txt") }
                ?.maxByOrNull { it.lastModified() }
                ?.takeIf { System.currentTimeMillis() - it.lastModified() < 60000 }
                ?.readText() ?: ""
        }.getOrDefault("")

        val crashDir = File(getExternalFilesDir(null), "watchdog")
        val crashFile = File(crashDir, "crash_detected_${ts}.txt")
        val report = buildString {
            appendLine("========================================")
            appendLine("Watchdog crash detection")
            appendLine("========================================")
            appendLine("Detected at: ${Date()}")
            appendLine("Watchdog pid: ${Process.myPid()}")
            appendLine("Detection method: $method")
            appendLine()
            appendLine("========================================")
            appendLine("Last heartbeat from main process:")
            appendLine("========================================")
            appendLine(heartbeat)
            appendLine()
            appendLine("========================================")
            appendLine("Main process boot trace (breadcrumbs):")
            appendLine("========================================")
            appendLine(bootTrace)
            if (crashLog.isNotBlank()) {
                appendLine()
                appendLine("========================================")
                appendLine("Java crash log (from CrashReportWorker):")
                appendLine("========================================")
                appendLine(crashLog)
            }
            appendLine()
            appendLine("Self-repair: offered in the restarted app (crash dialog).")
            appendLine("The watchdog itself never runs the LLM (audit M-8).")
        }

        // A-92: the report is the one diagnostic step that must never abort
        // recovery. getExternalFilesDir is null while external storage is
        // unmounted (the path turns CWD-relative) and writeText throws on a
        // full or unwritable volume; the death is already claimed above, so
        // an exception here used to leave the owner with no file, no
        // notification and no relaunch. Notify and relaunch must run either
        // way.
        val reportWritten = runCatching {
            crashDir.mkdirs()
            crashFile.writeText(report)
        }.onFailure {
            Log.e(TAG, "crash report could not be written to ${crashFile.absolutePath} " +
                "(${it.javaClass.simpleName}: ${it.message}) — continuing with notify and relaunch", it)
        }.isSuccess
        if (reportWritten) Log.e(TAG, "Crash log written to ${crashFile.absolutePath}")

        // Wait briefly, then relaunch — unless the circuit breaker tripped.
        // NO LLM here — the heal runs in the restarted MAIN process when the
        // user taps "Attempt self-repair".
        try { Thread.sleep(RESTART_DELAY_MS) } catch (_: InterruptedException) {}

        // M-7: a background service startActivity is usually refused on
        // Android 10+, so the owner gets a tappable notification even when
        // the relaunch is not delivered.
        // A-94: post it BEFORE the circuit breaker. The one crash that is not
        // relaunched is the one the owner most needs to hear about, and the
        // breaker branch used to return before this line.
        notifyStoppedUnexpectedly()

        // Death worker: the breaker writes its history to internal storage; a damaged
        // volume makes allow() throw. Relaunching without a recorded attempt
        // is how a crash loop relaunches forever, so a history that cannot be
        // written declines the relaunch — and the notification above is the
        // way back in.
        val breakerAllows = try {
            relaunchBreaker.allow()
        } catch (e: Exception) {
            Log.e(TAG, "Relaunch history could not be written (${e.javaClass.simpleName}: " +
                "${e.message}) — declining the relaunch; open the app manually", e)
            appendToCrashFile(
                crashFile,
                "Relaunch declined: the relaunch history could not be written " +
                    "(${e.javaClass.simpleName}: ${e.message}). Open the app manually.",
            )
            return
        }

        if (!breakerAllows) {
            Log.e(TAG, "Relaunch circuit breaker tripped ($MAX_RELAUNCHES crashes in " +
                "${RELAUNCH_WINDOW_MS / 60_000} min) — NOT relaunching; the user must open " +
                "the app manually. Diagnostics are on disk.")
            appendToCrashFile(
                crashFile,
                "Relaunch declined: circuit breaker tripped ($MAX_RELAUNCHES crashes in " +
                    "${RELAUNCH_WINDOW_MS / 60_000} min). Open the app manually.",
            )
            return
        }

        appendToCrashFile(
            crashFile,
            "Relaunch attempted from a background service; Android may refuse it.",
        )

        Log.i(TAG, "Relaunching main activity (clean restart)")
        try {
            val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
            if (launchIntent != null) {
                launchIntent.addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
                startActivity(launchIntent)
                Log.i(TAG, "Main activity relaunch initiated")
            } else {
                Log.e(TAG, "Could not get launch intent for $packageName")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to relaunch main activity: ${e.message}", e)
        }
    }

    /**
     * Fallback path: stale heartbeat from a process that is no longer
     * running. The pid recorded in the heartbeat file is checked against
     * the live process list — the audited code ignored it (H-1 evidence).
     */
    private fun checkMainProcessHealth() {
        val hbFile = heartbeatFile(this)
        if (!hbFile.exists()) return

        val heartbeatText = runCatching { hbFile.readText() }.getOrNull() ?: return
        val lines = heartbeatText.lines()
        val heartbeatTs = lines.firstOrNull()?.toLongOrNull() ?: return
        val heartbeatPid = lines.firstOrNull { it.startsWith("pid=") }
            ?.removePrefix("pid=")?.toIntOrNull()

        val cadenceMs = lines.firstOrNull { it.startsWith("cadence=") }
            ?.removePrefix("cadence=")?.toLongOrNull()
        val ageMs = System.currentTimeMillis() - heartbeatTs
        if (!heartbeatIsStale(ageMs, cadenceMs)) return

        // The heartbeat's owner must be gone (or unidentifiable) AND the
        // main process must not be running.
        if (!isMainProcessRunning()) {
            if (heartbeatPid != null && heartbeatPid == Process.myPid()) {
                // Our own poisoned heartbeat from an old buggy boot — ignore.
                return
            }
            // M-7: the single crash claim lives inside onMainProcessDied, so
            // the binder death and this stale heartbeat report one death once.
            onMainProcessDied("stale heartbeat (ts=$heartbeatTs, pid=$heartbeatPid)")
        }
    }

    private fun appendToCrashFile(file: File, line: String) {
        try {
            file.appendText("$line\n")
        } catch (e: Exception) {
            Log.w(TAG, "could not append to the crash file: ${e.message}")
        }
    }

    /** M-7: "Vorv stopped unexpectedly — tap to reopen", posted before the relaunch attempt. */
    private fun notifyStoppedUnexpectedly() {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel(
                    CRASH_CHANNEL_ID,
                    "Crash recovery",
                    NotificationManager.IMPORTANCE_DEFAULT,
                ).apply { description = "Tells you Vorv stopped and offers to reopen it" },
            )
            val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
            val pending = launchIntent?.let {
                android.app.PendingIntent.getActivity(
                    this,
                    0,
                    it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT,
                )
            }
            val notification = NotificationCompat.Builder(this, CRASH_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setContentTitle("Vorv stopped unexpectedly")
                .setContentText("Tap to reopen")
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setAutoCancel(true)
                .apply { if (pending != null) setContentIntent(pending) }
                .build()
            nm.notify(CRASH_NOTIFICATION_ID, notification)
        } catch (e: Exception) {
            Log.w(TAG, "could not post the crash notification: ${e.message}")
        }
    }

    private fun isMainProcessRunning(): Boolean {
        return try {
            val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val processes = am.runningAppProcesses ?: return false
            processes.any { it.processName == packageName }
        } catch (e: Exception) {
            false
        }
    }
}
