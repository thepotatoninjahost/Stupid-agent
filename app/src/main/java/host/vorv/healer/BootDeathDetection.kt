package host.vorv.healer

import android.content.Context

/**
 * The boot's one decision about the previous session, in one place.
 *
 * The owner's complaint (2026-12-29): Vorv crashed while a task was running
 * and said nothing about it on the next launch. The reason was a gate, not a
 * missing signal: the app only looked for evidence when the previous boot
 * trace did NOT end with BOOT_COMPLETE — and BOOT_COMPLETE is written when
 * the FIRST FRAME is drawn. A crash that happened later (the only kind that
 * matters, because that is when a task is running) left a boot trace that
 * looked finished, so the evidence was never even read.
 *
 * So this object reads the evidence UNCONDITIONALLY and decides from it. The
 * boot trace only adds wording; it never decides.
 */
object BootDeathDetection {

    /**
     * What the app does about the previous session.
     *
     * [line] is the line shown to the owner — null when there is nothing
     * worth saying, so an ordinary launch does not train the owner to ignore
     * the line that matters.
     */
    data class Plan(
        /** True only when the evidence says the previous session crashed. */
        val crashed: Boolean,
        /** The evidence itself, as the pure rule decided it. */
        val verdict: DeathEvidence.Verdict?,
        /** The line for the owner, or null when there is nothing to say. */
        val line: String?,
        /** The facts every part of the app reads. Null when nothing happened. */
        val facts: CrashFacts?,
    )

    /**
     * Read the evidence and decide. [previousBootFinished] is the previous
     * boot trace's last word; it is wording, not a gate.
     */
    fun detect(
        ctx: Context,
        prevBootStart: Long?,
        previousBootFinished: Boolean,
    ): Plan {
        val death = runCatching {
            DeathEvidence.ofExit(ctx, prevBootStart)
        }.getOrNull()
        val crashed = death?.crashed == true
        val line = when {
            crashed -> death?.detail
            death?.endedAbnormally == true -> death.detail
            !previousBootFinished ->
                "the previous boot did not finish, but nothing says it crashed: " +
                    (death?.detail ?: "no evidence found")
            else -> null
        }
        return Plan(
            crashed = crashed,
            verdict = death,
            line = line,
            facts = CrashBootNotice.factsFor(death),
        )
    }
}
