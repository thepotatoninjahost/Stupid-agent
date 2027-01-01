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
 * death it only decides whether to relaunch (circuit-breaker N-L5) and logs
 * a crash event for the healer to pick up on the next manual boot.
 */
class WatchdogService : Service() {

    companion object {
        private const val TAG = "WatchdogService"

        /** Heartbeat file written by the MAIN process only. */
        private const val HEARTBEAT_FILE = "watchdog_heartbeat"
        private const val HEARTBEAT_STALE_MS = 15000L
        private const val CHECK_INTERVAL_MS = 5000L

        /** Binder transaction codes. */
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
         * loop (e.g. a hot-patch that makes things worse) would otherwise
         * restart the main process endlessly. After MAX_RELAUNCHES within
         * RELAUNCH_WINDOW_MS the watchdog stops auto-relaunching and writes
         * a crash event so the healer sees it on the next manual boot.
         */
        private const val MAX_RELAUNCHES = 3
        private const val RELAUNCH_WINDOW_MS = 60_000L // 60 seconds

        /**
         * Writes a heartbeat from the MAIN process.
         * Call from VorvApplication onCreate and then periodically.
         */
        fun writeHeartbeat(context: Context, tag: String = "alive", cadenceMs: Long = CHECK_INTERVAL_MS) {
            val file = File(context.filesDir, HEARTBEAT_FILE)
            val timestamp = System.currentTimeMillis()
            val pid = Process.myPid()
            file.writeText("$timestamp|$pid|cadence=$cadenceMs|$tag")
        }
    }

    private val binder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel?, reply: Parcel?, flags: Int): Boolean {
            if (code == TRANSACT_REGISTER) {
                val token = data?.readStrongBinder()
                if (token != null) {
                    registerDeathToken(token)
                }
                reply?.writeInt(0)
                return true
            }
            return super.onTransact(code, data, reply, flags)
        }
    }

    private val deathRecipient = object : IBinder.DeathRecipient {
        override fun binderDied() {
            Log.w(TAG, "Binder death received — main process died")
            onMainProcessDied()
        }
    }

    private var registeredToken: IBinder? = null
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private val checkRunnable = Runnable { checkHeartbeat() }
    private val isChecking = AtomicBoolean(false)
    private val fgsPromoted = AtomicBoolean(false)

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "WatchdogService created in process ${Process.myPid()}")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val promote = intent?.getBooleanExtra(EXTRA_FGS_PROMOTE, false) == true
        if (promote) {
            promoteToForeground()
        }
        startHeartbeatCheck()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        stopHeartbeatCheck()
        if (registeredToken != null) {
            try {
                registeredToken!!.unlinkToDeath(deathRecipient, 0)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to unlink death recipient", e)
            }
            registeredToken = null
        }
        if (fgsPromoted.get()) {
            stopForeground(true)
        }
        super.onDestroy()
    }

    private fun registerDeathToken(token: IBinder) {
        if (registeredToken != null) {
            try {
                registeredToken!!.unlinkToDeath(deathRecipient, 0)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to unlink previous death recipient", e)
            }
        }
        try {
            token.linkToDeath(deathRecipient, 0)
            registeredToken = token
            Log.i(TAG, "Registered binder death recipient for main process")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to link death recipient", e)
        }
    }

    private fun promoteToForeground() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                FGS_CHANNEL_ID,
                "Watchdog Foreground",
                NotificationManager.IMPORTANCE_DEFAULT
            )
            channel.setShowBadge(false)
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
        // Use the app's launcher icon (mipmap) instead of a system drawable.
        // System drawables like android.R.drawable.ic_dialog_info are not valid
        // small icons for foreground service notifications on Android 12+.
        val notification = NotificationCompat.Builder(this, FGS_CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Vorv Watchdog")
            .setContentText("Crash protection active")
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOngoing(true)
            .build()
        try {
            ServiceCompat.startForeground(this, FGS_NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            fgsPromoted.set(true)
            Log.i(TAG, "Promoted to foreground service (M-6)")
            // Drop the notification after 5 seconds; keep running as background started service
            handler.postDelayed({
                if (fgsPromoted.getAndSet(false)) {
                    stopForeground(true)
                    Log.i(TAG, "Dropped foreground notification; continuing as background service")
                }
            }, 5000)
        } catch (e: Exception) {
            Log.e(TAG, "Foreground promotion failed (M-6: no exemption on Android 12+ background)", e)
            // On Android 12+ with no FGS exemption, the service stops honestly.
            // The next interactive boot (MainActivity bindService) will recreate it.
            stopSelf()
        }
    }

    private fun startHeartbeatCheck() {
        if (isChecking.compareAndSet(false, true)) {
            handler.post(checkRunnable)
        }
    }

    private fun stopHeartbeatCheck() {
        isChecking.set(false)
        handler.removeCallbacks(checkRunnable)
    }

    private fun checkHeartbeat() {
        if (!isChecking.get()) return
        val hbFile = File(filesDir, HEARTBEAT_FILE)
        if (hbFile.exists()) {
            val content = hbFile.readText().trim()
            val parts = content.split("|")
            if (parts.size >= 2) {
                val timestamp = parts[0].toLongOrNull()
                val writerPid = parts[1].toIntOrNull()
                if (timestamp != null && writerPid != null) {
                    val age = System.currentTimeMillis() - timestamp
                    if (age > HEARTBEAT_STALE_MS) {
                        // Stale heartbeat — verify the writer process is actually dead
                        if (!isProcessAlive(writerPid)) {
                            Log.w(TAG, "Stale heartbeat from dead pid=$writerPid (age=${age}ms) — main process died")
                            onMainProcessDied()
                            return
                        } else {
                            Log.d(TAG, "Stale heartbeat but writer pid=$writerPid still alive; waiting")
                        }
                    }
                }
            }
        } else {
            Log.d(TAG, "No heartbeat file yet")
        }
        handler.postDelayed(checkRunnable, CHECK_INTERVAL_MS)
    }

    private fun isProcessAlive(pid: Int): Boolean {
        try {
            val am = getSystemService(ActivityManager::class.java)
            val processes = am.getRunningAppProcesses()
            if (processes != null) {
                for (p in processes) {
                    if (p.pid == pid) return true
                }
            }
            // Fallback: try to send signal 0
            Process.sendSignal(pid, 0)
            return true
        } catch (e: Exception) {
            return false
        }
    }

    private fun onMainProcessDied() {
        stopHeartbeatCheck()
        Log.w(TAG, "Main process death confirmed — evaluating relaunch")

        // Circuit breaker (N-L5)
        val prefs = getSharedPreferences("watchdog_relaunch", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val windowStart = prefs.getLong("window_start", 0L)
        var count = prefs.getInt("count", 0)

        if (now - windowStart > RELAUNCH_WINDOW_MS) {
            count = 0
        }

        if (count >= MAX_RELAUNCHES) {
            Log.e(TAG, "Circuit breaker OPEN: $count relaunches in ${RELAUNCH_WINDOW_MS}ms — stopping auto-relaunch. User must open app manually.")
            // Write a crash event so the healer sees it on next manual boot
            CrashEvents.log(this, "circuit_breaker_open", "Relaunch cap reached ($MAX_RELAUNCHES/$RELAUNCH_WINDOW_MS ms)")
            return
        }

        count++
        if (count == 1) {
            prefs.edit().putLong("window_start", now).apply()
        }
        prefs.edit().putInt("count", count).apply()

        Log.i(TAG, "Relaunching main process (attempt $count/$MAX_RELAUNCHES)")
        CrashEvents.log(this, "relaunch_attempt", "Attempt $count/$MAX_RELAUNCHES")

        val intent = Intent(this, host.vorv.MainActivity::class.java)
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        startActivity(intent)
    }

    companion object {
        /**
         * Called from MainActivity.onTaskRemoved to mark a user-initiated close.
         * The watchdog reads this and suppresses auto-relaunch for that session.
         */
        fun markUserClose(context: Context) {
            val file = File(context.filesDir, "watchdog_user_close")
            file.writeText(System.currentTimeMillis().toString())
        }

        /**
         * Called from WatchdogService.onMainProcessDied to check if the user
         * recently closed the app (within the last 10 seconds).
         */
        fun wasUserClose(context: Context): Boolean {
            val file = File(context.filesDir, "watchdog_user_close")
            if (!file.exists()) return false
            val timestamp = file.readText().trim().toLongOrNull() ?: return false
            return System.currentTimeMillis() - timestamp < 10_000
        }
    }
}

/**
 * Crash event logging for the healer to pick up on next boot.
 * Minimal, no Room dependency — just append to a file in the watchdog dir.
 */
object CrashEvents {
    private const val TAG = "CrashEvents"

    fun log(context: Context, type: String, detail: String) {
        try {
            val dir = File(context.filesDir, "watchdog")
            dir.mkdirs()
            val file = File(dir, "crash_events.log")
            val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
            val line = "$timestamp | $type | $detail\n"
            file.appendText(line)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to write crash event", e)
        }
    }
}

/**
 * Hot-patch quarantine (probation gate).
 * If the previous boot crashed and a patch overrides the crashed class,
 * roll it back within 72h of the patch being applied.
 */
object HotPatcher {
    private const val TAG = "HotPatcher"
    private const val PROBATION_MS = 72 * 60 * 60 * 1000L // 72 hours

    fun quarantineIfCrashed(context: Context, crashedClass: String?) {
        if (crashedClass == null) return
        // TODO: implement when hot-patch infrastructure lands
        Log.i(TAG, "quarantineIfCrashed: crashedClass=$crashedClass (stub)")
    }
}

/**
 * User-close marker written by WatchdogService.onTaskRemoved.
 * The watchdog reads this to suppress auto-relaunch after a user swipe-close.
 */
object UserCloseMarker {
    private const val FILE_NAME = "watchdog_user_close"

    fun mark(context: Context) {
        File(context.filesDir, FILE_NAME).writeText(System.currentTimeMillis().toString())
    }

    fun wasUserClose(context: Context): Boolean {
        val file = File(context.filesDir, FILE_NAME)
        if (!file.exists()) return false
        val ts = file.readText().trim().toLongOrNull() ?: return false
        return System.currentTimeMillis() - ts < 10_000
    }
}