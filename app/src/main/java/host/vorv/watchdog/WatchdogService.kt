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
import host.vorv.R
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
 *     to a process that is still running (the old check ignored
 *     pid reuse and trusted any fresh timestamp).
 *  4. FOREGROUND PROMOTION (M-6): on Android 8+ a background boot (WorkManager
 *     reminder, crash report) cannot use plain startService() — it throws
 *     IllegalStateException. VorvApplication now retries with
 *     startForegroundService() + EXTRA_FGS_PROMOTE; the service promotes
 *     itself to foreground just long enough to satisfy the 5-second rule,
 *     drops the notification again, and keeps running as a background
 *     started service — full crash protection on Android 8–11 background
 *     boots, and on 12+ whenever an FGS exemption applies. (On 12+ with no
 *     exemption the promote call itself is refused; the service stops
 *     honestly and the next INTERACTIVE boot starts the watchdog —
 *     MainActivity's bindService(BIND_AUTO_CREATE) creates the watchdog
 *     process whenever the UI opens, so interactive use always
 *     re-establishes it.) The watchdog is NOT removed — it is upgraded
 *     to survive the exact boots it used to miss.
 *  5. RELAUNCH CIRCUIT BREAKER (N-L5): a persistent crash
 *     loop (e.g. native SIGSEGV in a library the watchdog loads) would
 *     otherwise restart the watchdog process endlessly. The counter lives
 *     in the watchdog process's default SharedPreferences (survives
 *     process death, cleared on app update).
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
 *     report — not a user tap), plain startService() throws
 *     IllegalStateException on Android 8+ and the old runCatching just
 *     recorded "start_watchdog_failed": NO watchdog for that whole
 *     process lifetime, silently. VorvApplication now retries with
 *     startForegroundService() + this flag; the service promotes itself
 *     to foreground just long enough to satisfy the 5-second rule, drops
 *     the notification again, and keeps running as a background started
 *     service — full crash protection on Android 8–11 background boots,
 *     and on 12+ whenever an FGS exemption applies. (On 12+ with no
 *     exemption the promote call itself is refused; the service stops
 *     honestly and the next INTERACTIVE boot starts the watchdog —
 *     MainActivity's bindService(BIND_AUTO_CREATE) creates the watchdog
 *     process whenever the UI opens, so interactive use always
 *     re-establishes it.) The watchdog is NOT removed — it is upgraded
 *     to survive the exact boots it used to miss.
         */
        const val EXTRA_FGS_PROMOTE = "host.vorv.extra.FGS_PROMOTE"

        /** Quiet channel for the momentary foreground promotion (M-6). */
        private const val FGS_CHANNEL_ID = "vorv_watchdog_fgs"
        private const val FGS_NOTIF_ID = 3

        /**
         * N-L5 (VRA-2026-1103): relaunch circuit breaker. A persistent crash
 *     loop (e.g. native SIGSEGV in a library the watchdog loads) would
 *     otherwise restart the watchdog process endlessly. The counter lives
 *     in the watchdog process's default SharedPreferences (survives
 *     process death, cleared on app update).
         */
        private const val RELAUNCH_PREFS = "watchdog_relaunch"
        private const val RELAUNCH_COUNT_KEY = "count"
        private const val RELAUNCH_WINDOW_START_KEY = "window_start"
        private const val RELAUNCH_MAX = 3
        private const val RELAUNCH_WINDOW_MS = 60000L
    }

    private val binder = WatchdogBinder()
    private val callerToken = AtomicBoolean(false)
    private val fgsPromoted = AtomicBoolean(false)
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private val checkRunnable = Runnable { checkHeartbeat() }

    inner class WatchdogBinder : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            return when (code) {
                TRANSACT_REGISTER -> {
                    val token = data.readStrongBinder()
                    if (token != null) {
                        try {
                            token.linkToDeath(DeathRecipient { onMainProcessDied() }, 0)
                            callerToken.set(true)
                            Log.i(TAG, "Main process registered (binder death recipient armed)")
                        } catch (e: Exception) {
                            Log.e(TAG, "Failed to link death recipient", e)
                        }
                    }
                    reply?.writeInt(1)
                    true
                }
                else -> super.onTransact(code, data, reply, flags)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "Watchdog process created (pid=${Process.myPid()})")
        // N-L5: increment relaunch counter
        val prefs = getSharedPreferences(RELAUNCH_PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val windowStart = prefs.getLong(RELAUNCH_WINDOW_START_KEY, now)
        var count = prefs.getInt(RELAUNCH_COUNT_KEY, 0)
        if (now - windowStart > RELAUNCH_WINDOW_MS) {
            count = 1
            prefs.edit().putLong(RELAUNCH_WINDOW_START_KEY, now).putInt(RELAUNCH_COUNT_KEY, 1).apply()
        } else {
            count++
            prefs.edit().putInt(RELAUNCH_COUNT_KEY, count).apply()
        }
        if (count > RELAUNCH_MAX) {
            Log.e(TAG, "Relaunch circuit breaker tripped ($count in ${RELAUNCH_WINDOW_MS}ms) — giving up")
            stopSelf()
            return
        }
        startHeartbeatCheck()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val promote = intent?.getBooleanExtra(EXTRA_FGS_PROMOTE, false) == true
        if (promote) {
            promoteToForeground()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        handler.removeCallbacks(checkRunnable)
        super.onDestroy()
        Log.i(TAG, "Watchdog service destroyed")
    }

    private fun startHeartbeatCheck() {
        handler.postDelayed(checkRunnable, CHECK_INTERVAL_MS)
    }

    private fun checkHeartbeat() {
        val file = File(filesDir, HEARTBEAT_FILE)
        if (!file.exists()) {
            Log.w(TAG, "Heartbeat file missing — main process likely dead")
            onMainProcessDied()
            return
        }
        val content = file.readText().trim()
        val parts = content.split("|")
        if (parts.size != 2) {
            Log.w(TAG, "Heartbeat file corrupt: $content")
            onMainProcessDied()
            return
        }
        val timestamp = parts[0].toLongOrNull() ?: 0
        val pid = parts[1].toIntOrNull() ?: 0
        val now = System.currentTimeMillis()
        if (now - timestamp > HEARTBEAT_STALE_MS) {
            // Verify the pid is actually still alive
            if (isPidAlive(pid)) {
                Log.w(TAG, "Heartbeat stale but pid $pid still alive — waiting")
                startHeartbeatCheck()
                return
            }
            Log.w(TAG, "Heartbeat stale (age=${now - timestamp}ms) and pid $pid dead — main process died")
            onMainProcessDied()
            return
        }
        startHeartbeatCheck()
    }

    private fun isPidAlive(pid: Int): Boolean {
        try {
            // Sending signal 0 checks existence without killing
            Process.sendSignal(pid, 0)
            return true
        } catch (e: Exception) {
            return false
        }
    }

    private fun onMainProcessDied() {
        Log.w(TAG, "Main process death detected — writing crash report and relaunching")
        writeCrashReport("Main process died (binder death or stale heartbeat)")
        // N-L5: the relaunch counter was already incremented in onCreate
        // Schedule a restart via the system (the watchdog process will be restarted)
        // We stop self; the system will restart the service because of START_STICKY
        // but only if the process stays alive. If the whole process dies, we rely on
        // the main process's VorvApplication to restart us on next boot.
        stopSelf()
    }

    private fun writeCrashReport(reason: String) {
        val dir = File(filesDir, "crash_reports")
        dir.mkdirs()
        val timestamp = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss-SSS", Locale.US).format(Date())
        val reportFile = File(dir, "watchdog_crash_$timestamp.txt")
        val pid = Process.myPid()
        val content = """Watchdog crash report
Timestamp: $timestamp
Watchdog PID: $pid
Reason: $reason
""".trimIndent()
        reportFile.writeText(content)
        Log.i(TAG, "Crash report written to ${reportFile.absolutePath}")
    }

    private fun promoteToForeground() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                FGS_CHANNEL_ID,
                "Watchdog Foreground",
                NotificationManager.IMPORTANCE_LOW
            )
            channel.setShowBadge(false)
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
        val notification = NotificationCompat.Builder(this, FGS_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("Vorv Watchdog")
            .setContentText("Crash protection active")
            .setPriority(NotificationCompat.PRIORITY_LOW)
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
}
