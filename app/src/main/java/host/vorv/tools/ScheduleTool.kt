package host.vorv.tools

import android.content.Context
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.await
import androidx.work.workDataOf
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import host.vorv.data.VorvPrefs
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.TimeUnit

/**
 * Pure validation for schedule minutes (audit findings M-5, M-6) — extracted
 * so it is unit-testable without WorkManager.
 */
object ScheduleValidator {
    const val MIN_MINUTES = 1L
    const val MAX_MINUTES = 7 * 24 * 60L   // 7 days

    /** null = acceptable; non-null = honest refusal reason. */
    fun checkMinutes(minutes: Double): String? = when {
        minutes < MIN_MINUTES -> "minutes must be >= $MIN_MINUTES (got $minutes)"
        minutes > MAX_MINUTES -> "refusing to schedule more than 7 days out ($minutes minutes) — " +
            "use a calendar app for long-term reminders"
        minutes.isNaN() || minutes.isInfinite() -> "minutes must be a finite number"
        else -> null
    }
}

/**
 * Persistence for the pending-reminder registry: WorkManager unique names
 * keyed by title, so schedule_cancel can find them across restarts.
 *
 * A registry that cannot be read is NOT an empty registry (finding 154): the
 * reminders are still queued in WorkManager, so treating the file as empty
 * forgot every one of them and left schedule_cancel with nothing to cancel.
 * [read] therefore tells the two apart, no method overwrites an unreadable
 * file, and the tools refuse instead of guessing.
 *
 * The read-modify-write is serialised (finding 155): DataStore makes one edit
 * atomic, not a read followed by a separate edit, so two schedules could both
 * see 19 entries, both pass the cap and one registration vanished under the
 * other's write.
 */
class ReminderRegistry(private val prefs: VorvPrefs) {

    data class Entry(val name: String, val title: String, val etaMs: Long)

    private sealed interface Loaded {
        data class Entries(val list: List<Entry>) : Loaded
        data class Unreadable(val why: String) : Loaded
    }

    private suspend fun read(): Loaded {
        val raw = prefs.scheduledReminders.first()
        if (raw.isBlank()) return Loaded.Entries(emptyList())
        return try {
            val arr = JsonParser.parseString(raw).asJsonArray
            Loaded.Entries(arr.map { el ->
                val o = el.asJsonObject
                Entry(
                    name = o.get("name").asString,
                    title = o.get("title").asString,
                    etaMs = o.get("etaMs").asLong,
                )
            })
        } catch (e: Exception) {
            Loaded.Unreadable(
                "the pending-reminder registry could not be read " +
                    "(${e.javaClass.simpleName}: ${e.message ?: "no message"})",
            )
        }
    }

    private suspend fun save(entries: List<Entry>) {
        val arr = com.google.gson.JsonArray()
        entries.forEach { e ->
            arr.add(JsonObject().apply {
                addProperty("name", e.name)
                addProperty("title", e.title)
                addProperty("etaMs", e.etaMs)
            })
        }
        prefs.setScheduledReminders(arr.toString())
    }

    suspend fun register(entry: Entry) = lock.withLock {
        when (val loaded = read()) {
            is Loaded.Unreadable -> throw IllegalStateException(
                "refusing to schedule a reminder: ${loaded.why}. The queued reminders are still " +
                    "in WorkManager and the registry file is left untouched, but they cannot be " +
                    "listed or cancelled until it is readable again.",
            )
            is Loaded.Entries -> {
                // A-80: only LIVE reminders are pending. A fired reminder is
                // removed by nobody (the worker cannot reach this registry),
                // so counting every entry ever registered refused the 21st
                // reminder for the rest of the install's life.
                val now = System.currentTimeMillis()
                val list = loaded.list.filterTo(mutableListOf()) { it.etaMs > now }
                // Cap pending reminders to prevent WorkManager flooding (audit M-5).
                if (list.size >= MAX_PENDING) {
                    throw IllegalStateException(
                        "Too many pending reminders (${list.size}, max $MAX_PENDING). Cancel some first.",
                    )
                }
                list.add(entry)
                save(list)
            }
        }
    }

    /** Audit M-9 rollback: remove a registry entry when its enqueue failed. */
    suspend fun rollback(name: String) = lock.withLock {
        when (val loaded = read()) {
            // Never rewrite a file we cannot read: that would erase reminders the
            // owner still expects. If the file cannot be read, the entry was
            // never written here anyway.
            is Loaded.Unreadable -> android.util.Log.w(
                "Vorv/Schedule",
                "not rolling back $name: ${loaded.why}",
            )
            is Loaded.Entries -> save(loaded.list.filter { it.name != name })
        }
    }

    /**
     * The entries [title] names (all when null), including ones whose time has
     * passed. Removes nothing: a reminder leaves the registry only after its
     * work was really cancelled (finding 156).
     */
    suspend fun peek(title: String?): List<Entry> = lock.withLock {
        when (val loaded = read()) {
            is Loaded.Unreadable -> throw IllegalStateException(
                "cannot cancel reminders: ${loaded.why}. The queued reminders are still in " +
                    "WorkManager; the registry file was not changed.",
            )
            is Loaded.Entries ->
                if (title.isNullOrBlank()) loaded.list else loaded.list.filter { it.title == title }
        }
    }

    /** Removes exactly [entries] — only entries whose work was really cancelled. */
    suspend fun forget(entries: List<Entry>) = lock.withLock {
        if (entries.isEmpty()) return@withLock
        when (val loaded = read()) {
            is Loaded.Unreadable -> android.util.Log.w(
                "Vorv/Schedule",
                "not forgetting ${entries.size} cancelled reminder(s): ${loaded.why}",
            )
            is Loaded.Entries -> save(loaded.list.filterNot { it in entries })
        }
    }

    private companion object {
        const val MAX_PENDING = 20

        /**
         * Process-wide, not per instance: two registries over the same
         * preferences still share one file, and the cap is a property of that
         * file. Guarding only one instance would leave the race open.
         */
        val lock = Mutex()
    }
}

/**
 * schedule — enqueue a delayed reminder via WorkManager.
 * Fires even if the app is killed. WorkManager persists across reboots.
 *
 * v0.6.0 (audit M-5, M-6): unique work names prevent flooding, minutes are
 * capped at 7 days, and a companion [ScheduleCancelTool] exists.
 */
class ScheduleTool(
    appContext: Context,
    private val registry: ReminderRegistry,
) : Tool {
    override val name = "schedule"
    override val description =
        "Schedule a reminder that fires N minutes from now (1 to 10080 = 7 days), even if " +
        "the app is closed or the phone reboots. Returns the reminder's unique name."

    override val timeoutMs: Long get() = 70_000L // confirmation dialog + dispatch
    override val maxCallsPerTask: Int get() = 10

    private val workManager = WorkManager.getInstance(appContext)

    override fun schema() = JsonObject().apply {
        addProperty("type", "object")
        add("properties", JsonObject().apply {
            add("title", JsonObject().apply { addProperty("type", "string"); addProperty("description", "Reminder title.") })
            add("text", JsonObject().apply { addProperty("type", "string"); addProperty("description", "Reminder body text.") })
            add("minutes", JsonObject().apply { addProperty("type", "number"); addProperty("description", "Minutes from now to fire. 1 to 10080.") })
            // The owner reads these five lines before he allows the reminder.
            add(host.vorv.agent.ConsentPlan.FIELD, host.vorv.agent.ConsentPlan.schema())
        })
        add("required", com.google.gson.JsonArray().apply {
            add("title"); add("text"); add("minutes"); add(host.vorv.agent.ConsentPlan.FIELD)
        })
    }

    override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult {
        val t0 = System.currentTimeMillis()
        val title = input.get("title")?.asString
            ?: return ToolResult(ok = false, output = "", error = "missing title", durationMs = System.currentTimeMillis() - t0)
        val text = input.get("text")?.asString
            ?: return ToolResult(ok = false, output = "", error = "missing text", durationMs = System.currentTimeMillis() - t0)
        val minutes = input.get("minutes")?.takeIf { !it.isJsonNull }?.asDouble
            ?: return ToolResult(ok = false, output = "", error = "missing minutes", durationMs = System.currentTimeMillis() - t0)

        ScheduleValidator.checkMinutes(minutes)?.let { refusal ->
            return ToolResult(ok = false, output = "", error = refusal, durationMs = System.currentTimeMillis() - t0)
        }

        if (ctx.confirm == null && ctx.decide == null && ctx.decidePlan == null) {
            return ToolResult(
                ok = false, output = "",
                error = "User confirmation bridge unavailable — refusing to schedule the reminder (fail closed).",
                durationMs = System.currentTimeMillis() - t0,
            )
        }
        val plan = host.vorv.agent.ConsentPlan.parse(
            input.get(host.vorv.agent.ConsentPlan.FIELD),
        )
        when (
            val decision = ctx.askConsent(
                plan = plan,
                rawLabel = "the exact reminder",
                rawDetail = "Title:\n$title\n\nText:\n$text\n\nIn:\n$minutes minutes",
            )
        ) {
            host.vorv.agent.ConsentDecision.ALLOWED -> Unit
            host.vorv.agent.ConsentDecision.DENIED ->
                return ToolResult(ok = false, output = "",
                    error = "User DENIED the reminder. It was not scheduled.",
                    durationMs = System.currentTimeMillis() - t0)
            host.vorv.agent.ConsentDecision.NO_ANSWER ->
                return ToolResult(ok = false, output = "",
                    error = noAnswerText("the reminder"),
                    durationMs = System.currentTimeMillis() - t0)
            host.vorv.agent.ConsentDecision.UNEXPLAINED ->
                return ToolResult(ok = false, output = "",
                    error = noPlanText("the reminder"),
                    durationMs = System.currentTimeMillis() - t0)
            is host.vorv.agent.ConsentDecision.FAILED ->
                return ToolResult(ok = false, output = "",
                    error = consentFailureText(decision.reason, "the reminder"),
                    durationMs = System.currentTimeMillis() - t0)
        }

        return try {
            val delay = minutes.toLong()
            // Finding 11: two reminders from the same reply share taskId and
            // iteration. A unique suffix keeps both WorkManager entries alive.
            val workName = "vorv_reminder_${ctx.taskId}_${ctx.iteration}_" +
                java.util.UUID.randomUUID().toString().take(8)
            // Audit M-9 — REGISTER FIRST, ENQUEUE SECOND (with rollback):
            // the old order (enqueue → register) left a reminder enqueued in
            // WorkManager but missing from the registry when register threw
            // at the 20-entry cap — existing but uncancellable. Now the cap
            // check and the registry write happen BEFORE the enqueue, and an
            // enqueue failure rolls the registry entry back.
            registry.register(
                ReminderRegistry.Entry(
                    name = workName,
                    title = title,
                    etaMs = System.currentTimeMillis() + delay * 60_000,
                )
            )
            try {
                val request = OneTimeWorkRequestBuilder<ReminderWorker>()
                    .setInitialDelay(delay, TimeUnit.MINUTES)
                    .setInputData(workDataOf(
                        "title" to title,
                        "text" to text,
                    ))
                    .build()
                // Unique name + REPLACE: a re-run of the same iteration can't
                // stack duplicates (audit M-5).
                workManager.enqueueUniqueWork(workName, androidx.work.ExistingWorkPolicy.REPLACE, request)
            } catch (e: kotlinx.coroutines.CancellationException) {
                try {
                    registry.rollback(workName)
                } catch (t: Throwable) {
                    Attempt.note("roll back reminder on STOP", t)
                }
                throw e
            } catch (e: Exception) {
                // Roll the registry entry back — nothing half-registered.
                try {
                    registry.rollback(workName)
                } catch (t: Throwable) {
                    Attempt.note("roll back reminder on enqueue failure", t)
                }
                throw e
            }

            ToolResult(
                ok = true,
                output = "Scheduled: '$title' in $delay minutes (work name: $workName). " +
                    "Will fire even if the app is killed. Cancel with schedule_cancel.",
                durationMs = System.currentTimeMillis() - t0,
                citation = Citation("exec", ctx.taskId, "schedule iter ${ctx.iteration}"),
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult(ok = false, output = "", error = "schedule failed: ${e.message}",
                durationMs = System.currentTimeMillis() - t0)
        }
    }
}

/**
 * schedule_cancel — cancel pending reminders by title, or all of them
 * (audit M-5: "no cancellation API").
 */
class ScheduleCancelTool(
    appContext: Context,
    private val registry: ReminderRegistry,
    /**
     * Cancels one unique work name. The default asks WorkManager and waits for
     * the answer; a test can hand in one that fails so the failure path is
     * exercised rather than assumed (finding 156).
     */
    private val cancelWork: suspend (String) -> Unit = { name ->
        // androidx.work.await() suspends until the Operation reports and throws
        // when it failed, which is the answer the old code never asked for.
        WorkManager.getInstance(appContext).cancelUniqueWork(name).await()
    },
) : Tool {
    override val name = "schedule_cancel"
    override val description =
        "Cancel pending scheduled reminders. Pass a title to cancel reminders with that " +
        "exact title, or omit it to cancel ALL pending reminders. Returns how many were cancelled."

    override val timeoutMs: Long get() = 10_000L
    override val maxCallsPerTask: Int get() = 20

    override fun schema() = JsonObject().apply {
        addProperty("type", "object")
        add("properties", JsonObject().apply {
            add("title", JsonObject().apply {
                addProperty("type", "string")
                addProperty("description", "Exact reminder title to cancel. Omit to cancel all.")
            })
        })
    }

    override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult {
        val t0 = System.currentTimeMillis()
        val title = input.get("title")?.takeIf { !it.isJsonNull }?.asString?.takeIf { it.isNotBlank() }

        return try {
            val matching = registry.peek(title)
            val cancelled = mutableListOf<ReminderRegistry.Entry>()
            val failed = mutableListOf<Pair<ReminderRegistry.Entry, String>>()
            // Cancel FIRST; the registry entry goes only after WorkManager says
            // the work is gone. The old order removed it first and ignored the
            // result, so a cancelled-that-was-not reminder kept firing but could
            // no longer be found or cancelled (finding 156).
            matching.forEach { entry ->
                try {
                    cancelWork(entry.name)
                    cancelled += entry
                } catch (c: kotlinx.coroutines.CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    failed += entry to (t.message ?: t.javaClass.simpleName)
                }
            }
            registry.forget(cancelled)
            val scope = if (title.isNullOrBlank()) "all pending reminders" else "reminders titled '$title'"
            if (failed.isNotEmpty()) {
                ToolResult(
                    ok = false,
                    output = "",
                    error = "schedule_cancel could not cancel ${failed.size} of ${matching.size} $scope: " +
                        failed.joinToString { "${it.first.title} (${it.second})" } +
                        ". Those are still listed and will still fire until cancelled.",
                    durationMs = System.currentTimeMillis() - t0,
                )
            } else {
                ToolResult(
                    ok = true,
                    output = if (matching.isEmpty()) {
                        "No $scope were pending."
                    } else {
                        "Cancelled ${matching.size} $scope: ${matching.joinToString { it.title }}"
                    },
                    durationMs = System.currentTimeMillis() - t0,
                    citation = Citation("exec", ctx.taskId, "schedule_cancel iter ${ctx.iteration}"),
                )
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult(ok = false, output = "", error = "schedule_cancel failed: ${e.message}",
                durationMs = System.currentTimeMillis() - t0)
        }
    }
}
