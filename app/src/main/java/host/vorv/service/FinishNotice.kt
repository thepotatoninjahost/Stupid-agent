package host.vorv.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import host.vorv.MainActivity
import host.vorv.tools.Attempt

/**
 * One line telling the owner what a task did, posted as a system notification
 * so it reaches him when Vorv is not on screen (docs/RULES.md: notify when a
 * task is done or needs him, even with the app closed).
 */
data class FinishNotice(
    /** The task row's id. Two notices for one task are told apart by it. */
    val taskId: String,
    /** The task's short name: the first line of what he asked, cut short. */
    val taskName: String,
    val outcome: FinishOutcome,
    /** One line of result, or the question he must answer. */
    val line: String,
)

enum class FinishOutcome {
    FINISHED,
    FAILED,
    NEEDS_YOU,
}

/**
 * The result of trying to tell him.
 *
 * [MAY_BE_HELD]: the notification was handed to Android, but battery saver is
 * on. Android may pause the app while the phone sleeps, so the app does not
 * claim the message reached him on time; it says so in one plain line.
 */
enum class PostResult {
    POSTED,
    MAY_BE_HELD,
    ON_SCREEN,
    OFF,
    NOT_ALLOWED,
    ALREADY,
    FAILED,
}

/**
 * Posts the finish/needs-you notice, on its own channel, from code that needs
 * no Activity — so it works while the app is in the background or closed.
 *
 * What Android allows is what it allows: this runs inside the app's own
 * process. If Android has killed that process, no code here runs. The notice
 * for a task therefore exists only while the task exists.
 */
object FinishNotifier {

    /** Its own channel: the owner can mute or lower it without touching the rest. */
    const val CHANNEL_ID = "vorv_finish"
    const val CHANNEL_NAME = "Vorv task results"

    private const val PREFS = "vorv_finish_notices"
    private const val POSTED_KEY = "posted_keys"
    private const val MAX_KEYS = 100
    internal const val NAME_CHARS = 40
    internal const val LINE_CHARS = 120

    fun post(
        context: Context,
        notice: FinishNotice,
        enabled: Boolean,
        appVisible: Boolean,
    ): PostResult {
        if (!enabled) return PostResult.OFF
        if (appVisible) return PostResult.ON_SCREEN
        if (!allowed(context)) return PostResult.NOT_ALLOWED

        val key = keyOf(notice)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val posted = readKeys(prefs)
        if (key in posted) return PostResult.ALREADY

        return try {
            ensureChannel(context)
            val manager =
                context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.notify(idOf(key), build(context, notice))
            writeKeys(prefs, posted + key)
            if (heldByBatterySaver(context)) PostResult.MAY_BE_HELD else PostResult.POSTED
        } catch (e: Exception) {
            // Nothing is marked as posted, so the next attempt may still tell him.
            Attempt.note("posting the finish notice", e)
            PostResult.FAILED
        }
    }

    /**
     * Why a notice may not arrive, in one plain line, or null when nothing is
     * known to be in the way. This is the sentence the app shows — it never
     * claims a message arrived.
     */
    fun deliveryWarning(context: Context): String? = when {
        !allowed(context) ->
            "Android has not allowed Vorv to send notifications, so this message cannot " +
                "arrive. Allow notifications for Vorv in Android Settings → Apps → Vorv → " +
                "Notifications."
        heldByBatterySaver(context) ->
            "Battery saver is on, so Android may pause Vorv while the phone is asleep. " +
                "A message can arrive late, or not until you open Vorv."
        else -> null
    }

    /** The notification's title: the task's short name and how it ended. */
    fun titleOf(notice: FinishNotice): String = "${shortName(notice.taskName)} — ${ending(notice.outcome)}"

    /** The notification's text: one line of result, or the question he must answer. */
    fun bodyOf(notice: FinishNotice): String =
        if (notice.outcome == FinishOutcome.NEEDS_YOU) {
            "Vorv is waiting for your answer: ${oneLine(notice.line)}"
        } else {
            oneLine(notice.line)
        }

    /** The first line of what he asked, trimmed to one short line. */
    fun shortName(name: String): String {
        val first = name.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }
            ?: return "Vorv task"
        return if (first.length > NAME_CHARS) first.take(NAME_CHARS - 1) + "…" else first
    }

    private fun ending(outcome: FinishOutcome): String = when (outcome) {
        FinishOutcome.FINISHED -> "finished"
        FinishOutcome.FAILED -> "failed"
        FinishOutcome.NEEDS_YOU -> "needs you"
    }

    private fun oneLine(line: String): String {
        val first = line.lineSequence()
            .map {
                it.trim()
                    .replace(Regex("^\\[uncited\\]\\s*", RegexOption.IGNORE_CASE), "")
                    .replace(Regex("\\s+"), " ")
            }
            .firstOrNull { it.isNotEmpty() }
            ?: return "No message."
        return if (first.length > LINE_CHARS) first.take(LINE_CHARS - 1) + "…" else first
    }

    /** One key per ending: the same ending twice is not two messages. */
    private fun keyOf(notice: FinishNotice): String =
        "${notice.taskId}|${notice.outcome}|${notice.line.hashCode()}"

    private fun idOf(key: String): Int = key.hashCode() and 0x7fffffff

    private fun readKeys(prefs: SharedPreferences): List<String> =
        prefs.getString(POSTED_KEY, "").orEmpty().split('\n').filter { it.isNotBlank() }

    private fun writeKeys(prefs: SharedPreferences, keys: List<String>) {
        // The list is a guard against a double post, not a history: keep it small.
        val kept = keys.takeLast(MAX_KEYS)
        prefs.edit().putString(POSTED_KEY, kept.joinToString("\n")).apply()
    }

    private fun allowed(context: Context): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED

    private fun heldByBatterySaver(context: Context): Boolean {
        val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return power.isPowerSaveMode
    }

    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            CHANNEL_NAME,
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "Tells you when a task finishes or waits for your answer"
        }
        manager.createNotificationChannel(channel)
    }

    private fun build(context: Context, notice: FinishNotice): Notification {
        // Tapping the notification opens the app, where the answer is.
        val open = PendingIntent.getActivity(
            context,
            idOf(keyOf(notice)),
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setContentTitle(titleOf(notice))
            .setContentText(bodyOf(notice))
            .setStyle(NotificationCompat.BigTextStyle().bigText(bodyOf(notice)))
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentIntent(open)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
    }
}
