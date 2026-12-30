package host.vorv.healer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The three sentences Vorv owes the owner after a crash.
 *
 * The owner's complaint (2026-12-29): Vorv crashed, said nothing, and the
 * task that was running was failed with one fixed sentence that named no
 * cause and pointed at no evidence. Then "why did you crash?" could not be
 * answered at all.
 *
 * These tests pin the wording rules, not the prose: a crash must be NAMED,
 * the evidence must be quoted, and the report must be pointed at.
 */
class CrashBootNoticeTest {

    private val crashed = CrashFacts(
        previousSessionCrashed = true,
        detail = "Android's exit history says CRASH (uncaught Java exception)",
    )

    private val killed = CrashFacts(
        previousSessionCrashed = false,
        previousSessionEndedAbnormally = true,
        detail = "Android ended it: LOW_MEMORY — a system kill, not a crash",
    )

    @Test
    fun `a crash after the window was up is still a crash`() {
        // The bug this covers: BOOT_COMPLETE is written when the FIRST FRAME
        // is drawn, so a crash that happened later left a boot trace that
        // looked finished. The old gate ("only look if the boot did not
        // finish") never even looked, so the crash was invisible.
        val verdict = DeathEvidence.Verdict(
            crashed = true,
            detail = "Android's exit history says CRASH (uncaught Java exception)",
        )
        val facts = CrashBootNotice.factsFor(verdict)
        assertNotNull("a crash after the first frame must still be reported", facts)
        assertTrue(facts!!.previousSessionCrashed)
        assertTrue(facts.hasSomethingToReport)
    }

    @Test
    fun `a crash when the boot did not finish is a crash too`() {
        val verdict = DeathEvidence.Verdict(crashed = true, detail = "a Java crash report was written")
        val facts = CrashBootNotice.factsFor(verdict)
        assertNotNull(facts)
        assertTrue(facts!!.previousSessionCrashed)
    }

    @Test
    fun `a clean end produces no facts`() {
        val verdict = DeathEvidence.Verdict(crashed = false, detail = "Android's exit history says USER_REQUESTED — ended, not crashed")
        assertNull(
            "an ordinary end must not produce a crash notice",
            CrashBootNotice.factsFor(verdict),
        )
    }

    @Test
    fun `a system kill produces facts that do not claim a crash`() {
        val verdict = DeathEvidence.Verdict(
            crashed = false,
            detail = "Android ended it: LOW_MEMORY — a system kill, not a crash",
            endedAbnormally = true,
        )
        val facts = CrashBootNotice.factsFor(verdict)
        assertNotNull(facts)
        assertFalse("a kill is not a crash", facts!!.previousSessionCrashed)
        assertTrue(facts.hasSomethingToReport)
    }

    @Test
    fun `the failed task row names the crash and points at the report`() {
        val text = CrashBootNotice.taskFailureText(crashed)
        assertTrue("the row must say it crashed: $text", text.contains("crashed"))
        assertTrue("the row must carry the evidence: $text", text.contains("exit history"))
        assertTrue(
            "the row must point at the report: $text",
            text.contains("crash_logs"),
        )
    }

    @Test
    fun `the failed task row does not claim a crash when there was none`() {
        val text = CrashBootNotice.taskFailureText(killed)
        assertFalse("a system kill is not a crash: $text", text.contains("crashed"))
        assertTrue("the row must say what happened: $text", text.contains("LOW_MEMORY"))
    }

    @Test
    fun `with no facts the row keeps the plain sentence`() {
        assertEquals(
            "Vorv stopped before this task finished; it is not running now.",
            CrashBootNotice.taskFailureText(null),
        )
        assertEquals(
            "Vorv stopped before this task finished; it is not running now.",
            CrashBootNotice.taskFailureText(
                CrashFacts(previousSessionCrashed = false, previousSessionEndedAbnormally = false),
            ),
        )
    }

    @Test
    fun `the chat notice says the session crashed and where the report is`() {
        val notice = CrashBootNotice.chatNotice(crashed)
        assertNotNull("a crash must be reported in the chat", notice)
        val text = notice!!
        assertTrue("the notice must say it crashed: $text", text.contains("crashed"))
        assertTrue("the notice must point at crash_logs: $text", text.contains("crash_logs"))
    }

    @Test
    fun `there is no chat notice when nothing happened`() {
        assertNull(CrashBootNotice.chatNotice(null))
        assertNull(
            CrashBootNotice.chatNotice(
                CrashFacts(previousSessionCrashed = false, previousSessionEndedAbnormally = false),
            ),
        )
    }

    @Test
    fun `the model context section tells it where the report is and forbids guessing`() {
        val section = CrashBootNotice.contextSection(crashed)
        assertNotNull("the model must be told about the crash", section)
        val text = section!!
        assertTrue("the section must say it crashed: $text", text.contains("crashed"))
        assertTrue(
            "the section must name the tool that reads the report: $text",
            text.contains("crash_logs"),
        )
        assertTrue(
            "the section must forbid inventing a cause: $text",
            text.contains("never invent"),
        )
    }

    @Test
    fun `the model context section is absent when nothing happened`() {
        assertNull(CrashBootNotice.contextSection(null))
        assertNull(
            CrashBootNotice.contextSection(
                CrashFacts(previousSessionCrashed = false, previousSessionEndedAbnormally = false),
            ),
        )
    }

    @Test
    fun `a killed session is never described as a crash in the context section`() {
        val section = CrashBootNotice.contextSection(killed)
        assertNotNull(section)
        val text = section!!
        assertFalse(
            "a system kill must not be announced as a crash: $text",
            text.contains("Vorv crashed"),
        )
        assertTrue("the section must say it was not a crash: $text", text.contains("not a crash"))
    }

    @Test
    fun `the context section is short enough for the prompt budget`() {
        val section = CrashBootNotice.contextSection(crashed)!!
        // The prompt budget is a real constraint (the owner has already seen
        // prompt-budget failures). A crash section that eats the budget is
        // worse than no crash section.
        assertTrue(
            "the crash section is ${section.length} characters — too long for a prompt section",
            section.length < 900,
        )
    }
}
