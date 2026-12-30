package host.vorv.healer

/**
 * What the boot knows about the previous session, and the three sentences it
 * has to produce from that knowledge.
 *
 * The owner's complaint (2026-12-29, screenshots): Vorv crashed, said nothing
 * about it on the next launch, and the task that was running was failed with
 * one fixed sentence — "Vorv stopped before this task finished; it is not
 * running now." — that named no cause and pointed at no evidence. When he
 * then asked "why did you crash?", the agent had nothing to answer with.
 *
 * The truth already exists at boot: [DeathEvidence] decides, once, how the
 * previous session ended and says why in one line. This file turns that
 * verdict into the words the owner and the agent need, in one place, so the
 * task row, the chat and the model's own context can never disagree.
 *
 * Nothing here touches Android: it is pure, so it is testable off-device.
 */
data class CrashFacts(
    /** True only when something independent says the previous session crashed. */
    val previousSessionCrashed: Boolean,
    /**
     * True when the previous session ended in a way that was not a clean exit
     * — a crash, or Android killing it. False for an ordinary close.
     */
    val previousSessionEndedAbnormally: Boolean = previousSessionCrashed,
    /**
     * One line naming the evidence, or why there is none. Null when the
     * previous session ended normally and there is nothing to say.
     */
    val detail: String? = null,
) {
    /** True when there is something worth telling the owner about. */
    val hasSomethingToReport: Boolean
        get() = previousSessionCrashed || previousSessionEndedAbnormally
}

object CrashBootNotice {

    /**
     * The facts the whole app reads, decided once, from the evidence.
     *
     * The boot trace is deliberately NOT a gate here. It used to be one, and
     * that was the bug: BOOT_COMPLETE is written when the first frame is
     * drawn, so a crash that happened later — while a task was running, which
     * is the only kind that matters — left a boot trace that looked finished
     * and was never even looked at. Vorv could crash all night and say
     * nothing about it.
     *
     * So the evidence decides, and the boot trace is only extra wording.
     */
    fun factsFor(verdict: DeathEvidence.Verdict?): CrashFacts? {
        if (verdict == null) return null
        if (verdict.crashed) {
            return CrashFacts(
                previousSessionCrashed = true,
                previousSessionEndedAbnormally = true,
                detail = verdict.detail,
            )
        }
        if (verdict.endedAbnormally) {
            // A kill is not a crash, but a task was still cut short, and the
            // owner has to be told it was a kill and not a bug.
            return CrashFacts(
                previousSessionCrashed = false,
                previousSessionEndedAbnormally = true,
                detail = verdict.detail,
            )
        }
        // Nothing says the session ended badly: there are no facts. The
        // wording about an unfinished boot lives in the boot's own verdict
        // line; the facts exist only for a crash or a kill.
        return null
    }

    /**
     * The sentence written onto a task row that was still running when the
     * process died.
     *
     * When the previous session crashed, the old fixed sentence was a lie by
     * omission: it said Vorv "stopped" without saying it crashed and without
     * saying where the evidence was, so the owner was left with a dead task
     * and no next step. Now the cause is named and the report is pointed at.
     */
    fun taskFailureText(facts: CrashFacts?): String {
        if (facts == null || !facts.hasSomethingToReport) {
            val extra = facts?.detail?.takeIf { it.isNotBlank() }
            return if (extra == null) {
                "Vorv stopped before this task finished; it is not running now."
            } else {
                // No crash is proven, but the boot did not finish: say that
                // much, and nothing more.
                "Vorv stopped before this task finished; it is not running now. $extra"
            }
        }
        if (!facts.previousSessionCrashed) {
            // Android ended it, or it was closed. Say exactly that — no crash
            // is claimed, because none is proven.
            return "Vorv stopped before this task finished; it is not running now. " +
                "It was not a crash: ${facts.detail.orEmpty()}"
        }
        return "Vorv crashed before this task finished, so it is not running now. " +
            "What the evidence says: ${facts.detail.orEmpty()} " +
            "The crash report is in crash_logs/ — ask Vorv to read it and it will tell you the cause."
    }

    /**
     * The chat line the owner reads when the crash could not be handled by the
     * agent itself (no working engine, so the agent cannot read its own
     * reports). Null when there is nothing to say.
     */
    fun chatNotice(facts: CrashFacts?): String? {
        if (facts == null || !facts.hasSomethingToReport) return null
        if (!facts.previousSessionCrashed) {
            // Android ended it — a kill, not a bug. Say so plainly: a task was
            // cut short and the owner deserves to know it was not a crash.
            return "The last session was stopped before its task finished. " +
                "It was not a crash. ${facts.detail.orEmpty()}"
        }
        return buildString {
            append("I crashed in the last session, so a task that was running then did not finish. ")
            facts.detail?.takeIf { it.isNotBlank() }?.let { append("What the evidence says: $it. ") }
            append(
                "The crash report is on this device in crash_logs/ — my crash_logs tool reads it " +
                    "(action=list, then action=read). That report is the cause; this line is only " +
                    "what the boot evidence alone says.",
            )
        }
    }

    /**
     * The section the model reads, so it KNOWS a crash happened and where the
     * evidence is. This is what makes "why did you crash?" answerable from
     * evidence instead of from nothing.
     *
     * It is deliberately short: it rides in every prompt, and the prompt
     * budget is a real constraint (the owner has already seen prompt-budget
     * failures). It also refuses to let the model guess a cause.
     */
    fun contextSection(facts: CrashFacts?): String? {
        if (facts == null || !facts.hasSomethingToReport) return null
        return if (facts.previousSessionCrashed) {
            buildString {
                appendLine("## The previous session crashed")
                appendLine(
                    "Vorv crashed in the previous session, so any task that was running then was cut short.",
                )
                facts.detail?.takeIf { it.isNotBlank() }?.let {
                    appendLine("What the evidence says: $it")
                }
                appendLine(
                    "The crash report is on this device in crash_logs/. Read it with the crash_logs " +
                        "tool (action=list, then action=read) before you say why it crashed. " +
                        "If you have not read the report, say what is known and that the report has not " +
                        "been read — never invent a stack trace, class or line number.",
                )
            }.trimEnd()
        } else {
            buildString {
                appendLine("## The previous session was stopped, not crashed")
                appendLine(
                    "The previous session ended without finishing. It was not a crash.",
                )
                facts.detail?.takeIf { it.isNotBlank() }?.let {
                    appendLine("What the evidence says: $it")
                }
                appendLine(
                    "Do not claim a crash. If the owner asks what happened, say exactly this.",
                )
            }.trimEnd()
        }
    }
}
