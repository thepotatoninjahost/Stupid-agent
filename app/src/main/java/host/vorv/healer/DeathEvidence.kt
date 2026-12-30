package host.vorv.healer

import android.content.Context
import java.io.File

/**
 * Did the previous launch actually crash? A boot that never wrote
 * BOOT_COMPLETE is NOT an answer to that question.
 *
 * The app used to assume "previous boot did not finish" meant "crashed", and
 * told the owner "Vorv crashed last time" on a launch that had simply been
 * closed, swiped away or killed by Android for memory. The owner's answer —
 * "it never crashed" — was correct, and the app was wrong.
 *
 * A crash is claimed only when something independent says so:
 *  - Android's own exit history names a crash reason (CRASH, CRASH_NATIVE,
 *    ANR, INITIALIZATION_FAILURE) for an exit at/after the previous boot's
 *    start, or
 *  - a Java crash report was written during that boot, or
 *  - the watchdog wrote a death detection during that boot.
 *
 * Anything else (no record, user closed it, system killed it) is reported as
 * what it is: an unfinished session, not a crash.
 */
object DeathEvidence {

    data class Verdict(
        val crashed: Boolean,
        /** One line naming the evidence, or why there is none. */
        val detail: String,
        /**
         * True when the session ended in a way that was not a clean exit —
         * a crash, or Android killing it. False for a normal exit (the owner
         * closed the app) and for "no evidence at all".
         *
         * This is what separates "the last session ended normally" from
         * "something happened to it", so a task row can say which without
         * claiming a crash that never happened.
         */
        val endedAbnormally: Boolean = crashed,
    )

    /** Reasons Android gives for an exit that is genuinely a crash. */
    fun isCrashReason(reason: Int): Boolean = reason ==
        android.app.ApplicationExitInfo.REASON_CRASH ||
        reason == android.app.ApplicationExitInfo.REASON_CRASH_NATIVE ||
        reason == android.app.ApplicationExitInfo.REASON_ANR ||
        reason == android.app.ApplicationExitInfo.REASON_INITIALIZATION_FAILURE

    /**
     * Reasons Android gives when it, not a bug, ended the process. These are
     * kills: the app must not call them a crash, and must not call them
     * nothing either — "Android killed it for memory" is the whole answer the
     * owner needs.
     */
    fun isKillReason(reason: Int): Boolean = when (reason) {
        android.app.ApplicationExitInfo.REASON_LOW_MEMORY,
        android.app.ApplicationExitInfo.REASON_SIGNALED,
        android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE,
        // REASON_MEMORY_LIMITER: documented value 17, not a constant in this compileSdk
        17,
        -> true
        else -> false
    }

    /**
     * Pure decision, so the rule can be tested without a device.
     *
     * Times are epoch millis; null means "none was found". [prevBootStart] is
     * the start of the boot that did not finish; a record older than it
     * belongs to an earlier session and is not evidence for this one.
     */
    fun decide(
        prevBootStart: Long?,
        osReason: Int?,
        osAt: Long?,
        javaCrashAt: Long?,
        watchdogAt: Long?,
        /** Non-null when Android's exit history could not be read at all. */
        osUnavailable: String? = null,
    ): Verdict {
        // #34: a null start is not permission to accept every timestamp. It
        // means the session's start was never recorded, so no dated record
        // can be tied to that session at all — accepting them made a
        // week-old crash file prove a launch it never belonged to.
        fun afterStart(t: Long?): Boolean =
            t != null && prevBootStart != null && t >= prevBootStart

        if (osReason != null && osAt != null && afterStart(osAt) && isCrashReason(osReason)) {
            return Verdict(true, "Android's exit history says ${NativeCrashHistory.reasonName(osReason)}")
        }
        if (afterStart(javaCrashAt)) {
            return Verdict(true, "a Java crash report was written during that session")
        }
        if (afterStart(watchdogAt)) {
            return Verdict(true, "the watchdog detected this process dying")
        }
        val why = when {
            prevBootStart == null ->
                "the previous session's start was not recorded, so no dated record can be tied to it"
            // #47: an unreadable history is not an empty one.
            osUnavailable != null ->
                "Android's exit history could not be read: $osUnavailable"
            osReason != null && osAt != null && afterStart(osAt) && isKillReason(osReason) ->
                "Android ended it: ${NativeCrashHistory.reasonName(osReason)} — a system kill, not a crash"
            osReason != null && osAt != null && afterStart(osAt) ->
                "Android's exit history says ${NativeCrashHistory.reasonName(osReason)} — ended, not crashed"
            osReason != null && osAt != null ->
                "Android's newest exit record is from an earlier session"
            else -> "Android kept no exit record for it"
        }
        return Verdict(false, "the previous boot did not finish, but nothing says it crashed: $why")
    }

    /**
     * The evidence-only decision, with no assumption about whether the boot
     * finished.
     *
     * [decide] above exists for the "previous boot did not finish" case and
     * says so in its wording. It cannot be used for the case that actually
     * bit the owner (2026-12-29): Vorv crashed AFTER the window was up, so
     * the boot trace ended with BOOT_COMPLETE and the boot looked finished —
     * and a crash that happens after the first frame was never detected at
     * all, on any launch, however many times it happened.
     *
     * Android's exit history does not care when the window came up. It records
     * the death and its reason, whatever the app was doing at the time, so it
     * is the evidence for this decision. The wording never says the boot did
     * not finish: that is a separate fact, and the caller adds it.
     */
    fun decideExit(
        osReason: Int?,
        osAt: Long?,
        javaCrashAt: Long?,
        watchdogAt: Long?,
        /** Non-null when Android's exit history could not be read at all. */
        osUnavailable: String? = null,
        /**
         * The start of the session the dated files are judged against. Null
         * when it could not be identified, and then NO dated file is used:
         * a crash report left on the device from last week must not be able to
         * prove this morning's launch.
         */
        sessionStart: Long? = null,
    ): Verdict {
        fun duringSession(t: Long?): Boolean =
            t != null && sessionStart != null && t >= sessionStart

        // Android's exit history holds the last few exits of this package, so
        // its newest record can be OLDER than the session we are asking
        // about (Android keeps no exit record for a force-stop, and the
        // history is capped). When the session's start is known, an exit
        // older than it belongs to an earlier session and must not be
        // reported as this session's death.
        val osExitIsThisSession = when {
            osAt == null -> false
            sessionStart == null -> true   // cannot be placed; the newest is the best evidence there is
            else -> osAt >= sessionStart
        }
        val usableOsReason = if (osExitIsThisSession) osReason else null

        if (usableOsReason != null && osAt != null && isCrashReason(usableOsReason)) {
            return Verdict(
                crashed = true,
                detail = "Android's exit history says ${NativeCrashHistory.reasonName(usableOsReason)}",
                endedAbnormally = true,
            )
        }
        if (duringSession(javaCrashAt)) {
            return Verdict(
                crashed = true,
                detail = "a Java crash report was written during that session",
                endedAbnormally = true,
            )
        }
        if (duringSession(watchdogAt)) {
            return Verdict(
                crashed = true,
                detail = "the watchdog detected this process dying",
                endedAbnormally = true,
            )
        }
        val why = when {
            osUnavailable != null ->
                "Android's exit history could not be read: $osUnavailable"
            osReason != null && !osExitIsThisSession ->
                "Android's newest exit record is from an earlier session"
            usableOsReason != null && isKillReason(usableOsReason) ->
                "Android ended it: ${NativeCrashHistory.reasonName(usableOsReason)} — a system kill, not a crash"
            usableOsReason != null ->
                "Android's exit history says ${NativeCrashHistory.reasonName(usableOsReason)} — ended, not crashed"
            javaCrashAt != null && !duringSession(javaCrashAt) ->
                "the newest crash report on the device is from an earlier session"
            watchdogAt != null && !duringSession(watchdogAt) ->
                "the newest watchdog detection on the device is from an earlier session"
            else -> "Android kept no exit record for it"
        }
        // A kill by Android ended the session abnormally; a clean exit (the
        // owner closed the app, or Android quit it politely) did not.
        val abnormal = usableOsReason != null && isKillReason(usableOsReason)
        return Verdict(crashed = false, detail = why, endedAbnormally = abnormal)
    }

    /** Gather the evidence from this phone and decide. */
    fun of(ctx: Context, prevBootStart: Long?): Verdict {
        val e = gather(ctx)
        return decide(
            prevBootStart = prevBootStart,
            osReason = e.exits.firstOrNull { it.crashed }?.reason,
            osAt = e.exits.firstOrNull { it.crashed }?.timestampMs,
            javaCrashAt = e.javaCrashAt,
            watchdogAt = e.watchdogAt,
            osUnavailable = e.osUnavailable,
        )
    }

    /**
     * The same evidence, judged WITHOUT assuming the previous boot failed to
     * finish.
     *
     * This is the decision the app must use for "did Vorv crash?", because
     * BOOT_COMPLETE is written when the first frame is drawn: a crash that
     * happens later — while a task is running, which is when it matters — left
     * a boot trace that ended with BOOT_COMPLETE, and the old gate
     * ("only look if the boot did not finish") never even looked. A crash
     * after the window was up was therefore invisible on every launch.
     */
    fun ofExit(ctx: Context, prevBootStart: Long?): Verdict {
        val e = gather(ctx)
        // The newest exit of the MAIN process. This app is running right now,
        // so the newest exit record is exactly how the previous session died:
        // a crash reason means it crashed, a kill reason means Android ended
        // it, and anything else means it ended without crashing. All three
        // are worth knowing; only the first is a crash.
        //
        // The watchdog process's exits are filtered out (see
        // [isMainProcess]): it is killed routinely and its death is not
        // Vorv's death.
        val chosen = e.exits.firstOrNull()
        return decideExit(
            osReason = chosen?.reason,
            osAt = chosen?.timestampMs,
            javaCrashAt = e.javaCrashAt,
            watchdogAt = e.watchdogAt,
            osUnavailable = e.osUnavailable,
            sessionStart = prevBootStart,
        )
    }

    /** Everything the phone can tell us about how the last session died. */
    private data class Evidence(
        /** Android's exit history, newest first. */
        val exits: List<NativeCrashHistory.Exit>,
        val javaCrashAt: Long?,
        val watchdogAt: Long?,
        val osUnavailable: String?,
    )

    private fun gather(ctx: Context): Evidence {
        val extDir = ctx.getExternalFilesDir(null)
        val osHistory = NativeCrashHistory.query(ctx)
        val javaCrashAt = extDir?.let { dir ->
            File(dir, "crash_logs").listFiles()
                ?.filter {
                    it.isFile && it.name.endsWith(".txt") &&
                        !it.name.startsWith("handled_") && !it.name.startsWith("crash_synthesized_")
                }
                ?.maxOfOrNull { it.lastModified() }
        }
        val watchdogAt = extDir?.let { dir ->
            File(dir, "watchdog").listFiles()
                ?.filter { it.isFile && it.name.startsWith("crash_detected") && it.name.endsWith(".txt") }
                ?.maxOfOrNull { it.lastModified() }
        }
        return Evidence(
            exits = osHistory.exits.filter { isMainProcess(it.processName, ctx.packageName) },
            javaCrashAt = javaCrashAt,
            watchdogAt = watchdogAt,
            osUnavailable = osHistory.failure,
        )
    }

    /**
     * Only the main process counts.
     *
     * Android's exit history is per PACKAGE, and Vorv runs a second process
     * (":watchdog") in the same package. The watchdog is killed routinely — it
     * is supposed to die when the app is closed — and a death of the watchdog
     * is not a death of Vorv. Counting it would put "Vorv crashed" on every
     * ordinary launch.
     */
    internal fun isMainProcess(processName: String?, packageName: String): Boolean {
        val name = processName?.trim().orEmpty()
        // An exit with no recorded process name cannot be placed; treat it as
        // the main process rather than throw the evidence away.
        if (name.isEmpty()) return true
        // A secondary process of the same package is written "pkg:process".
        if (name.contains(':')) return false
        return name == packageName
    }
}
