package host.vorv.tools

import com.google.gson.JsonObject
import host.vorv.linux.LinuxSystem
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * shell — the tool the model must reach for, now backed by the app's own
 * Linux system instead of Termux.
 *
 * A [FakeGuest] stands in for proot so the CONTRACT is pinned without a
 * device: consent comes before any execution, a denied command never runs,
 * the workspace is bound where the description promises, the real exit code
 * and stderr come back, and a missing root filesystem is an honest error
 * rather than invented output.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class ShellToolTest {

    private class FakeGuest(
        private val available: Boolean = true,
        private val result: LinuxSystem.Shell = LinuxSystem.Shell(0, "ok\n", null, false),
        private val explode: Exception? = null,
    ) : GuestShell {
        val calls = mutableListOf<Triple<String, List<Pair<String, String>>, String>>()
        var lastTimeoutMs: Long = -1
        override fun isAvailable() = available
        override suspend fun run(
            command: String,
            timeoutMs: Long,
            binds: List<Pair<String, String>>,
            workDir: String,
        ): LinuxSystem.Shell {
            lastTimeoutMs = timeoutMs
            calls += Triple(command, binds, workDir)
            explode?.let { throw it }
            return result
        }
    }

    private val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
    private val workspace = "content://com.android.externalstorage.documents/tree/primary%3AVorv"

    @After
    fun clearSession() = SessionGrants.resetForTest()

    // A-36: the description promised /workspace unconditionally, but only a
    // primary-storage tree is bound. The model must be told the condition.
    @Test
    fun `the description does not promise an unbound workspace`() {
        val description = ShellTool(FakeGuest(), context).description
        assertTrue(description.contains("primary storage"))
        assertTrue(description.contains("NOT bound"))
        assertFalse(description.contains("workspace folder is visible at /workspace"))
    }

    /** The model's five lines; every consent-gated call must carry them. */
    private fun plan() = JsonObject().apply {
        addProperty("what", "Read the Linux system's version.")
        addProperty("why", "Check the toolchain before a build.")
        addProperty("touches", "Only the Linux system; no file is changed.")
        addProperty("can_go_wrong", "Nothing: it reads one string.")
        addProperty("proof", "The command's real output is returned.")
    }

    private fun input(command: String = "apk --version") =
        JsonObject().apply {
            addProperty("command", command)
            add(host.vorv.agent.ConsentPlan.FIELD, plan())
        }

    private fun ctx(confirm: (suspend (String) -> Boolean)? = null, workspaceUri: String? = null) =
        ToolContext(taskId = "t1", iteration = 1, workspaceUri = workspaceUri, confirm = confirm)

    /**
     * #6 (code review, 2026-11-20): nothing in production ever armed the
     * dead-shell wall, so the fail-fast guard, the Setup card and the BLOCKED
     * prompt line all described a state the app could not reach.
     */
    @Test
    fun `a dispatch that throws arms the dead-shell wall`() = runBlocking {
        val guest = FakeGuest(explode = IllegalStateException("proot died"))
        val r = ShellTool(guest, context).run(input(), ctx(confirm = { true }))
        assertFalse(r.ok)
        assertTrue(r.error!!.contains("Nothing ran"))
        assertTrue(SessionGrants.shellBlocked)
        assertEquals("the failure must be the wall's reason", true, SessionGrants.shellBlockedReason!!.contains("proot died"))
        // And the NEXT call probes once (0.9.93) before failing fast, because
        // the guest starts a fresh proot per command and may well answer now.
        val again = ShellTool(guest, context).run(input(), ctx(confirm = { true }))
        assertFalse(again.ok)
        assertTrue(again.error!!.contains("disabled for the rest of this session"))
        assertEquals("one probe and no further command", 2, guest.calls.size)
        assertEquals("the probe", "true", guest.calls.last().first)
    }

    @Test
    fun `missing command fails before anything else`() = runBlocking {
        val guest = FakeGuest()
        val r = ShellTool(guest, context).run(JsonObject(), ctx(confirm = { true }))
        assertFalse(r.ok)
        assertEquals("missing command", r.error)
        assertTrue(guest.calls.isEmpty())
    }

    @Test
    fun `no consent bridge means fail closed`() = runBlocking {
        val guest = FakeGuest()
        val r = ShellTool(guest, context).run(input(), ctx(confirm = null))
        assertFalse(r.ok)
        assertTrue(r.error!!.contains("fail closed"))
        assertTrue(guest.calls.isEmpty())
    }

    @Test
    fun `a denied command never reaches the guest`() = runBlocking {
        val guest = FakeGuest()
        val seen = mutableListOf<String>()
        val r = ShellTool(guest, context).run(input("rm -rf /root"), ctx(confirm = { seen += it; false }))
        assertFalse(r.ok)
        assertTrue(r.error!!.contains("DENIED"))
        assertTrue(guest.calls.isEmpty())
        assertTrue("the dialog shows the plan", seen.single().contains("What I want to do:"))
        assertFalse("the raw command stays folded away", seen.single().contains("rm -rf /root"))
    }

    @Test
    fun `an approved command runs and reports the real result`() = runBlocking {
        val guest = FakeGuest(result = LinuxSystem.Shell(0, "Alpine 3.20\n", null, false))
        val r = ShellTool(guest, context).run(input("cat /etc/alpine-release"), ctx(confirm = { true }))
        assertTrue(r.ok)
        assertEquals(0, r.exitCode)
        assertEquals("Alpine 3.20", r.output)
        assertEquals("cat /etc/alpine-release", guest.calls.single().first)
    }

    @Test
    fun `the granted workspace is bound at the path the description promises`() = runBlocking {
        val guest = FakeGuest()
        val r = ShellTool(guest, context).run(input(), ctx(confirm = { true }, workspaceUri = workspace))
        assertTrue(r.ok)
        val (_, binds, workDir) = guest.calls.single()
        assertEquals(listOf("/storage/emulated/0/Vorv" to ShellTool.GUEST_WORKSPACE), binds)
        assertEquals(ShellTool.GUEST_WORKSPACE, workDir)
    }

    @Test
    fun `without a workspace the guest starts in root's home`() = runBlocking {
        val guest = FakeGuest()
        ShellTool(guest, context).run(input(), ctx(confirm = { true }))
        assertEquals("/root", guest.calls.single().third)
    }

    @Test
    fun `a missing Linux system is an honest error, not a fake success`() = runBlocking {
        val guest = FakeGuest(available = false)
        val r = ShellTool(guest, context).run(input(), ctx(confirm = { true }))
        assertFalse(r.ok)
        assertTrue(r.error!!.contains("no Linux system"))
        assertTrue(guest.calls.isEmpty())
    }

    /**
     * #74: the consent dialog used to be shown BEFORE the guest was asked
     * whether it exists, so the owner approved a command the same call then
     * refused to run. The refusal must come first.
     */
    @Test
    fun `an unavailable guest is refused before the owner is asked`() = runBlocking {
        val guest = FakeGuest(available = false)
        var asked = 0
        val r = ShellTool(guest, context).run(input(), ctx(confirm = { asked++; true }))
        assertFalse(r.ok)
        assertEquals("the owner must not approve a command that cannot run", 0, asked)
        assertTrue(guest.calls.isEmpty())
    }

    /** A-26: a bad timeout value is the default, not a thrown NumberFormatException. */
    @Test
    fun `a non-numeric timeout uses the default instead of crashing`() = runBlocking {
        val guest = FakeGuest()
        val bad = input().apply { addProperty("timeout_ms", "soon") }
        val r = ShellTool(guest, context).run(bad, ctx(confirm = { true }))
        assertTrue(r.ok)
        assertEquals(60_000L, guest.lastTimeoutMs)
    }

    @Test
    fun `an explicit null timeout uses the default`() = runBlocking {
        val guest = FakeGuest()
        val bad = input().apply { add("timeout_ms", com.google.gson.JsonNull.INSTANCE) }
        val r = ShellTool(guest, context).run(bad, ctx(confirm = { true }))
        assertTrue(r.ok)
        assertEquals(60_000L, guest.lastTimeoutMs)
    }

    @Test
    fun `a non-zero exit keeps the code and the stderr`() = runBlocking {
        val guest = FakeGuest(result = LinuxSystem.Shell(127, "", "sh: nope: not found", false))
        val r = ShellTool(guest, context).run(input("nope"), ctx(confirm = { true }))
        assertFalse(r.ok)
        assertEquals(127, r.exitCode)
        assertEquals("sh: nope: not found", r.stderr)
        assertTrue(r.error!!.contains("127"))
    }

    @Test
    fun `a timeout says what is known and what is not`() = runBlocking {
        val guest = FakeGuest(result = LinuxSystem.Shell(-1, "partial", "timed out", true))
        val r = ShellTool(guest, context).run(input("sleep 999"), ctx(confirm = { true }))
        assertFalse(r.ok)
        assertTrue(r.error!!.contains("UNKNOWN"))
        // A timed-out command must not count as a verified round-trip.
        assertFalse(SessionGrants.shellVerified)
    }

    @Test
    fun `the session grant replaces the dialog and is audited`() = runBlocking {
        val guest = FakeGuest()
        var asked = 0
        val audit = mutableListOf<Triple<String, String, String>>()
        SessionGrants.auditSink = { kind, summary, details -> audit += Triple(kind, summary, details) }
        SessionGrants.grantShellForSession()
        val tool = ShellTool(guest, context)
        val confirm = suspend { _: String -> asked++; true }
        tool.run(input("id"), ctx(confirm = confirm))
        // A-208: the summary is cut at 200 chars; the DETAILS must carry the
        // complete command, because that is the record the grant replaces the
        // per-command dialog with.
        val longCommand = "echo " + "a".repeat(240)
        tool.run(input(longCommand), ctx(confirm = confirm))
        assertEquals("the session grant must skip the dialog", 0, asked)
        assertEquals(2, guest.calls.size)
        assertEquals(2, audit.size)
        assertEquals(2, SessionGrants.autoRunCount)

        val first = com.google.gson.JsonParser.parseString(audit[0].third).asJsonObject
        assertEquals("shell_session_auto", audit[0].first)
        assertEquals("id", first.get("command").asString)
        assertEquals(1, first.get("n").asInt)

        val second = com.google.gson.JsonParser.parseString(audit[1].third).asJsonObject
        assertEquals("the complete command, not the summary", longCommand, second.get("command").asString)
        assertEquals(2, second.get("n").asInt)
        assertEquals("the summary is capped at 200 chars", 200, audit[1].second.length)
        assertTrue("the command is longer than its summary", longCommand.length > audit[1].second.length)
    }

    @Test
    fun `cwd is passed through and the timeout is clamped`() = runBlocking {
        val guest = FakeGuest()
        val input = input("pwd").apply {
            addProperty("cwd", "/tmp")
            addProperty("timeout_ms", 1)
        }
        ShellTool(guest, context).run(input, ctx(confirm = { true }))
        assertEquals("/tmp", guest.calls.single().third)
        assertEquals("a 1 ms request cannot undercut the 1 s floor", 1_000L, guest.lastTimeoutMs)

        val high = input("pwd").apply { addProperty("timeout_ms", 999_999) }
        ShellTool(guest, context).run(high, ctx(confirm = { true }))
        assertEquals("a 999 s request is capped at 600 s", 600_000L, guest.lastTimeoutMs)
    }

    /**
     * 0.9.93: a package install needs minutes. The old 60 s default killed
     * `apt-get install` mid-transaction, which is what wedged the guest.
     */
    @Test
    fun `a package install gets the long default budget`() = runBlocking {
        val guest = FakeGuest()
        ShellTool(guest, context).run(input("apt-get install -y openjdk-17-jdk-headless"), ctx(confirm = { true }))
        assertEquals(600_000L, guest.lastTimeoutMs)
    }

    /**
     * 0.9.95: the owner's screenshot showed a Gradle build inside Vorv's own
     * computer cut off by the default budget, and the Linux system left
     * "disabled". A build gets the whole ceiling by default, so it is either
     * given the time it needs or never started.
     */
    @Test
    fun `a build gets the long default budget`() = runBlocking {
        val guest = FakeGuest()
        ShellTool(guest, context).run(input("./gradlew assembleDebug --no-daemon"), ctx(confirm = { true }))
        assertEquals(600_000L, guest.lastTimeoutMs)
    }

    @Test
    fun `an ordinary command keeps the short default budget`() = runBlocking {
        val guest = FakeGuest()
        ShellTool(guest, context).run(input("ls -la"), ctx(confirm = { true }))
        assertEquals(60_000L, guest.lastTimeoutMs)
    }

    @Test
    fun `an explicit timeout still wins over the package default`() = runBlocking {
        val guest = FakeGuest()
        val asked = input("apt-get install -y git").apply { addProperty("timeout_ms", 90_000) }
        ShellTool(guest, context).run(asked, ctx(confirm = { true }))
        assertEquals(90_000L, guest.lastTimeoutMs)
    }

    /**
     * 0.9.93: the wall was armed by one kill that did not take, but the guest
     * starts a fresh proot for every command, so it can well answer now. A
     * blocked guest is probed once, and a guest that answers clears the wall.
     */
    @Test
    fun `a blocked guest is probed and the wall is lifted when it answers`() = runBlocking {
        val guest = FakeGuest()
        SessionGrants.blockShell("no answer")
        val r = ShellTool(guest, context).run(input(), ctx(confirm = { true }))
        assertTrue("the command must run after a successful probe: ${r.error}", r.ok)
        assertEquals("the probe runs first", listOf("true", "apk --version"), guest.calls.map { it.first })
        assertFalse("the stale wall must be lifted", SessionGrants.shellBlocked)
    }

    @Test
    fun `a blocked guest that does not answer stays blocked`() = runBlocking {
        val guest = FakeGuest(result = LinuxSystem.Shell(-1, "", "no answer", true))
        SessionGrants.blockShell("no answer")
        val r = ShellTool(guest, context).run(input(), ctx(confirm = { true }))
        assertFalse(r.ok)
        assertTrue(r.error!!.contains("disabled for the rest of this session"))
        assertTrue("only the probe may have run", guest.calls.map { it.first } == listOf("true"))
        assertTrue("the wall must stay", SessionGrants.shellBlocked)
    }

    @Test
    fun `a command that never ran is named as such and proves nothing`() = runBlocking {
        // proot could not start: exit -1, nothing executed. The old code marked
        // the shell "verified" here — the knowledge gate opened on a command
        // that never ran — and reported "exited with code -1".
        val guest = FakeGuest(
            result = LinuxSystem.Shell(-1, "", "Linux is not provisioned yet — open Setup and finish the install.", false),
        )
        val r = ShellTool(guest, context).run(input(), ctx(confirm = { true }))
        assertFalse(r.ok)
        assertTrue("error was: ${r.error}", r.error!!.contains("never ran"))
        assertTrue("error was: ${r.error}", r.error!!.contains("not provisioned"))
        assertFalse("a command that never ran must not open the shell gate", SessionGrants.shellVerified)
    }

    @Test
    fun `a real exit code still opens the shell gate`() = runBlocking {
        val guest = FakeGuest(result = LinuxSystem.Shell(127, "", "sh: nope: not found", false))
        ShellTool(guest, context).run(input(), ctx(confirm = { true }))
        assertTrue("a command that ran proves the guest works", SessionGrants.shellVerified)
    }

    @Test
    fun `its description tells the model a package manager exists`() {
        val d = ShellTool(FakeGuest(), context).description
        // R-1 (review 2026-11-14): the guest is Debian 12, not Alpine.
        assertTrue(d.contains("apt-get install -y"))
        assertFalse("the description offers apk on a Debian system", d.contains("apk add"))
        assertTrue(d.contains(ShellTool.GUEST_WORKSPACE))
    }
}
