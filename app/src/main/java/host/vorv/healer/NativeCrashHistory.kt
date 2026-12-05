package host.vorv.healer

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Real evidence about why the process died last time, read from Android itself
 * instead of inferred from breadcrumbs.
 *
 * Android keeps a per-app exit history ([ActivityManager.getHistoricalProcessExitReasons];
 * the entry type is the top-level [ApplicationExitInfo] on current SDKs)
 * that includes NATIVE crashes and ANRs — and, for a debuggable build, the
 * tombstone/ANR trace bytes. That is the tool the previous builds were missing,
 * which is why their reports said "unknown" and had to guess. Nothing here needs
 * root: the API only ever returns this app's own exits.
 *
 * Everything that cannot be read is reported as unavailable — never invented.
 */
object NativeCrashHistory {

    /** One recorded exit of this process. */
    data class Exit(
        val timestampMs: Long,
        val reason: Int,
        val reasonName: String,
        val description: String,
        val processName: String,
        val trace: String?,
        val traceUnavailableReason: String?,
    ) {
        /**
         * Deaths worth explaining. INITIALIZATION_FAILURE belongs here: an app
         * whose Application object threw on create exits with that reason and
         * no exception handler ever sees it, so [DeathEvidence.isCrashReason]
         * already counted it while this list did not — [latestCrash] therefore
         * skipped the one record that explained the death.
         */
        val crashed: Boolean
            get() = reason == ApplicationExitInfo.REASON_CRASH ||
                reason == ApplicationExitInfo.REASON_CRASH_NATIVE ||
                reason == ApplicationExitInfo.REASON_ANR ||
                reason == ApplicationExitInfo.REASON_INITIALIZATION_FAILURE
    }

    private const val MAX_TRACE_CHARS = 60_000

    /**
     * The exits Android knows, plus why the query itself failed when it did.
     *
     * #47: the whole query used to be swallowed into an empty list, so an API
     * failure reached the owner as "Android kept no exit record" — the exact
     * conflation this class promises not to make.
     */
    internal data class ExitQuery(
        val exits: List<Exit>,
        /** Non-null when Android's exit history could not be read at all. */
        val failure: String?,
    )

    /**
     * Recent exits, newest first, with the failure named separately. [fetch]
     * is the platform call, injectable so a test can make it throw.
     */
    internal fun query(
        ctx: Context,
        limit: Int = 10,
        fetch: (ActivityManager, String, Int) -> List<ApplicationExitInfo> = { am, pkg, n ->
            am.getHistoricalProcessExitReasons(pkg, 0, n)
        },
    ): ExitQuery {
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            ?: return ExitQuery(emptyList(), "ActivityManager is unavailable")
        return try {
            ExitQuery(
                exits = fetch(am, ctx.packageName, limit)
                    .mapNotNull { info -> runCatching { read(info) }.getOrNull() }
                    .sortedByDescending { it.timestampMs },
                failure = null,
            )
        } catch (e: Exception) {
            ExitQuery(emptyList(), "${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /**
     * Recent exits, newest first. Empty when there are none. A failed query is
     * empty here too — use [query] where the difference matters.
     */
    fun recent(ctx: Context, limit: Int = 10): List<Exit> = query(ctx, limit).exits

    /**
     * The newest exit that needs explaining (crash or ANR) at or after [sinceMs].
     * [sinceMs] = 0 means "any".
     */
    fun latestCrash(ctx: Context, sinceMs: Long = 0L): Exit? =
        recent(ctx).firstOrNull { it.crashed && it.timestampMs >= sinceMs }

    /**
     * #48: a tombstone's useful half is its END — the abort message and the
     * backtrace. Keeping the first 60 K chars dropped exactly that. The cap is
     * still enforced, from the top, and the cut is stated.
     */
    internal fun traceTail(text: String, cap: Int = MAX_TRACE_CHARS): String {
        if (text.length <= cap) return text
        val omitted = text.length - cap
        return "…($omitted characters omitted from the top; the abort message and " +
            "backtrace are at the end)…\n" + text.takeLast(cap)
    }

    private fun read(info: ApplicationExitInfo): Exit {
        var trace: String? = null
        var note: String? = null
        runCatching {
            info.traceInputStream?.use { input ->
                val bytes = input.readBytes()
                trace = traceTail(String(bytes, Charsets.UTF_8))
            }
        }.onFailure { note = "the trace could not be read: ${it.message}" }
        if (trace == null && note == null) {
            note = "Android keeps traces for an ANR, and (from API 31) a native-crash tombstone. " +
                "A Java uncaught exception (REASON_CRASH) has no OS trace: the stack has to come " +
                "from the app's own crash handler."
        }
        return Exit(
            timestampMs = info.timestamp,
            reason = info.reason,
            reasonName = reasonName(info.reason),
            description = info.description.orEmpty(),
            processName = info.processName.orEmpty(),
            trace = trace,
            traceUnavailableReason = note,
        )
    }

    /** The OS constant name, so a report never says "reason 5". */
    fun reasonName(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
        ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
        ApplicationExitInfo.REASON_CRASH -> "CRASH (uncaught Java exception)"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE (native tombstone)"
        ApplicationExitInfo.REASON_ANR -> "ANR (not responding)"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INITIALIZATION_FAILURE"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "PERMISSION_CHANGE"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
        ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEPENDENCY_DIED"
        ApplicationExitInfo.REASON_OTHER -> "OTHER"
        // Documented value 17 ("Added in version 37.2"); the constant is not in
        // this compileSdk, so the number is written out with this comment.
        17 -> "MEMORY_LIMITER (the platform's app memory limiter)"
        else -> "UNKNOWN($reason)"
    }

    /** A report body that states what is fact and what is missing. */
    fun format(exit: Exit): String {
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date(exit.timestampMs))
        val sb = StringBuilder()
        sb.appendLine("========================================")
        sb.appendLine("Vorv crash report (REAL — from Android's exit history)")
        sb.appendLine("========================================")
        sb.appendLine("Process : ${exit.processName}")
        sb.appendLine("Died at : $stamp")
        sb.appendLine("Reason  : ${exit.reasonName}")
        if (exit.description.isNotBlank()) sb.appendLine("Detail  : ${exit.description}")
        sb.appendLine("========================================")
        if (exit.trace != null) {
            sb.appendLine("Trace supplied by the OS (verbatim):")
            sb.appendLine("========================================")
            sb.appendLine(exit.trace)
        } else {
            sb.appendLine("No trace from the OS: ${exit.traceUnavailableReason}")
            sb.appendLine("The reason above is still Android's own record, not a guess.")
        }
        return sb.toString()
    }
}
