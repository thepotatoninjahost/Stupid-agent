package host.vorv.healer

import android.app.ApplicationExitInfo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The evidence-only crash decision.
 *
 * The bug this covers (2026-12-29): the crash gate was "the previous boot
 * trace does not end with BOOT_COMPLETE". BOOT_COMPLETE is written when the
 * FIRST FRAME is drawn, so a crash that happened later — while a task was
 * running, which is the only kind that matters — left a boot trace that looked
 * finished and was never even looked at. Vorv could crash all night and say
 * nothing about it.
 *
 * So the decision now comes from Android's exit history, and these tests pin
 * that rule: a crash reason is a crash; a kill is not; the watchdog's own
 * death is not Vorv's death; and an exit from an earlier session cannot prove
 * this one.
 */
@RunWith(RobolectricTestRunner::class)
class DeathEvidenceExitTest {

    private val sessionStart = 1_000_000L

    @Test
    fun `a crash in the exit history is a crash even when the boot finished`() {
        val v = DeathEvidence.decideExit(
            osReason = ApplicationExitInfo.REASON_CRASH,
            osAt = sessionStart + 60_000,
            javaCrashAt = null,
            watchdogAt = null,
            sessionStart = sessionStart,
        )
        assertTrue("an exit history crash is a crash", v.crashed)
        assertTrue(v.endedAbnormally)
        assertTrue(
            "the verdict must name the reason: ${v.detail}",
            v.detail.contains("CRASH"),
        )
    }

    @Test
    fun `a native crash is a crash`() {
        val v = DeathEvidence.decideExit(
            osReason = ApplicationExitInfo.REASON_CRASH_NATIVE,
            osAt = sessionStart + 1_000,
            javaCrashAt = null,
            watchdogAt = null,
            sessionStart = sessionStart,
        )
        assertTrue(v.crashed)
    }

    @Test
    fun `an ANR is a crash`() {
        val v = DeathEvidence.decideExit(
            osReason = ApplicationExitInfo.REASON_ANR,
            osAt = sessionStart + 1_000,
            javaCrashAt = null,
            watchdogAt = null,
            sessionStart = sessionStart,
        )
        assertTrue(v.crashed)
    }

    @Test
    fun `a low memory kill is not a crash but is an abnormal end`() {
        val v = DeathEvidence.decideExit(
            osReason = ApplicationExitInfo.REASON_LOW_MEMORY,
            osAt = sessionStart + 1_000,
            javaCrashAt = null,
            watchdogAt = null,
            sessionStart = sessionStart,
        )
        assertFalse("a system kill is not a crash", v.crashed)
        assertTrue("it did end abnormally", v.endedAbnormally)
        assertTrue(
            "the verdict must say what happened: ${v.detail}",
            v.detail.contains("LOW_MEMORY"),
        )
    }

    @Test
    fun `the owner closing the app is not a crash and not abnormal`() {
        val v = DeathEvidence.decideExit(
            osReason = ApplicationExitInfo.REASON_USER_REQUESTED,
            osAt = sessionStart + 1_000,
            javaCrashAt = null,
            watchdogAt = null,
            sessionStart = sessionStart,
        )
        assertFalse(v.crashed)
        assertFalse("a close is a normal end", v.endedAbnormally)
    }

    @Test
    fun `an exit record from an earlier session cannot prove this one`() {
        val v = DeathEvidence.decideExit(
            osReason = ApplicationExitInfo.REASON_CRASH,
            osAt = sessionStart - 60_000,
            javaCrashAt = null,
            watchdogAt = null,
            sessionStart = sessionStart,
        )
        assertFalse(
            "last week's crash is not this session's crash: ${v.detail}",
            v.crashed,
        )
        assertTrue(
            "the verdict must say so: ${v.detail}",
            v.detail.contains("earlier session"),
        )
    }

    @Test
    fun `a crash report written during the session is a crash`() {
        val v = DeathEvidence.decideExit(
            osReason = null,
            osAt = null,
            javaCrashAt = sessionStart + 5_000,
            watchdogAt = null,
            sessionStart = sessionStart,
        )
        assertTrue(v.crashed)
        assertTrue(v.detail.contains("Java crash report"))
    }

    @Test
    fun `a crash report from an earlier session is not a crash`() {
        val v = DeathEvidence.decideExit(
            osReason = null,
            osAt = null,
            javaCrashAt = sessionStart - 5_000,
            watchdogAt = null,
            sessionStart = sessionStart,
        )
        assertFalse(v.crashed)
    }

    @Test
    fun `no dated record is used when the session start is unknown`() {
        val v = DeathEvidence.decideExit(
            osReason = null,
            osAt = null,
            javaCrashAt = 42L,
            watchdogAt = 43L,
            sessionStart = null,
        )
        assertFalse(
            "a report that cannot be placed in a session proves nothing: ${v.detail}",
            v.crashed,
        )
    }

    @Test
    fun `no exit record at all is not a crash`() {
        val v = DeathEvidence.decideExit(
            osReason = null,
            osAt = null,
            javaCrashAt = null,
            watchdogAt = null,
            sessionStart = sessionStart,
        )
        assertFalse(v.crashed)
        assertFalse(v.endedAbnormally)
        assertTrue(v.detail.contains("no exit record"))
    }

    @Test
    fun `an unreadable exit history is named, not treated as empty`() {
        val v = DeathEvidence.decideExit(
            osReason = null,
            osAt = null,
            javaCrashAt = null,
            watchdogAt = null,
            osUnavailable = "SecurityException",
            sessionStart = sessionStart,
        )
        assertFalse(v.crashed)
        assertTrue(
            "the verdict must name the failure: ${v.detail}",
            v.detail.contains("could not be read"),
        )
    }

    @Test
    fun `the watchdog process is not Vorv`() {
        assertTrue(
            "the main process counts",
            DeathEvidence.isMainProcess("host.vorv", "host.vorv"),
        )
        assertFalse(
            "the watchdog is killed routinely — its death is not Vorv's death",
            DeathEvidence.isMainProcess("host.vorv:watchdog", "host.vorv"),
        )
        assertFalse(
            "any secondary process is not the main one",
            DeathEvidence.isMainProcess("host.vorv:other", "host.vorv"),
        )
    }

    @Test
    fun `an exit with no process name is kept rather than thrown away`() {
        assertTrue(
            "an exit that cannot be placed might still be ours",
            DeathEvidence.isMainProcess("", "host.vorv"),
        )
        assertTrue(
            "an exit with no process name might still be ours",
            DeathEvidence.isMainProcess(null, "host.vorv"),
        )
    }
}
