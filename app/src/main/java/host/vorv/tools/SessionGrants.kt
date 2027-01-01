package host.vorv.tools

/**
 * SessionGrants — session-scoped shell access state (v0.6.15).
 *
 * WHY THIS EXISTS. Third real-world test finding: asked to use the shell,
 * Vorv answered "I don't have access" WITHOUT EVER CALLING the shell tool.
 * The tool was registered, reachable and one consent dialog away — but its
 * description enumerated setup prerequisites, which a small model
 * reads as a disclaimer of unavailability, and the system prompt carried
 * live status only for the workspace, never for the shell. The
 * model guessed, guessed "no", and the honest-error machinery never even
 * fired. Two fixes, both anchored here:
 *
 *   1. KNOWLEDGE — [markShellVerified] records that the guest Linux shell
 *      actually round-tripped this session (the Setup probe passed, or a
 *      real shell command completed). The kernel's system prompt then tells
 *      the model the LIVE truth via [statusLine] instead of letting it
 *      guess. When nothing is verified yet, the line explicitly forbids
 *      the false-denial move: call the tool, report its honest error.
 *
 *   2. CONSENT ERGONOMICS — [shellAllCommands] is the user's explicit,
 *      session-scoped answer: "Allow all shell commands this session",
 *      chosen on the consent dialog itself (never the default, never
 *      silent). While it holds, ShellTool skips the per-command dialog but
 *      (a) counts every auto-run and (b) audits the COMPLETE command
 *      through [auditSink] into the episode log — the consent surface moves
 *      from per-command dialogs to a per-session grant plus a permanent,
 *      reviewable trail. Revocable anytime from Setup; dies with the
 *      process; never persisted to disk.
 *
 *   3. THE DEAD-SHELL CIRCUIT BREAKER (v0.6.16, field finding #4) — when a
 *      dispatched command never comes back (rootfs missing, proot killed),
 *      the model used to retry the SAME call
 *      and burn its 30s timeout again and again while the user watched a
 *      task that could not be stopped. [blockShell] records the wall;
 *      ShellTool then fails FAST — no consent, no dispatch, no 30s wait —
 *      with the exact manual fix, until a verified round-trip (Setup probe
 *      passing, or a real command completing) calls [markShellVerified],
 *      which clears the block. Fail-closed in the other direction too:
 *      the block never silently lifts.
 *
 * WHY A PROCESS-LEVEL SINGLETON: binary
 * compatibility with REGISTERED PATCHES. Changing ToolContext's or
 * KernelApi.run's signature would crash every previously-approved patch
 * with NoSuchMethodError. This object adds zero signatures; old patches
 * keep working exactly as before (they simply never see session state —
 * they always ask per command, the behavior they were built for).
 *
 * Fail-closed stance: this object grants NOTHING by itself. It only stores
 * what the user explicitly chose, and the tool still runs every other gate
 * (consent, Linux payload present) before executing.
 */
object SessionGrants {

    /** The user's explicit "all shell commands this session" grant. */
    @Volatile
    private var shellAllCommandsFlag: Boolean = false

    /** Wall-clock ms of the first verified guest-shell round-trip this session. */
    @Volatile
    private var shellVerifiedAtFlag: Long? = null

    /** Commands executed under the session grant (audit counter). */
    @Volatile
    private var autoRunCountValue: Int = 0

    /**
     * v0.6.16: why shell is currently dead (dispatch never came back), or
     * null when it isn't. First wall wins — it is the one the user needs to
     * fix; later identical walls don't replace the original diagnosis.
     */
    @Volatile
    private var shellBlockedReasonFlag: String? = null

    /**
     * Audit channel installed by AgentViewModel → Room episode log. Every
     * command run under the session grant passes through here with its
     * COMPLETE text — the grant replaces the per-command dialog, not the
     * record of what ran. Null (tests, no UI yet) → counted but unlogged;
     * the counter still shows in Setup.
     */
    @Volatile
    var auditSink: (suspend (kind: String, summary: String, detailsJson: String) -> Unit)? = null

    // ------------------------------------------------------------- state

    val shellAllCommands: Boolean get() = shellAllCommandsFlag
    val shellVerified: Boolean get() = shellVerifiedAtFlag != null
    val shellVerifiedAt: Long? get() = shellVerifiedAtFlag
    val autoRunCount: Int get() = autoRunCountValue
    val shellBlocked: Boolean get() = shellBlockedReasonFlag != null
    val shellBlockedReason: String? get() = shellBlockedReasonFlag

    /** The user chose "Allow all shell commands this session" on a consent dialog. */
    fun grantShellForSession() {
        shellAllCommandsFlag = true
    }

    /** Revoke (Setup button) — the very next command asks again. */
    fun revokeShellGrant() {
        shellAllCommandsFlag = false
    }

    /**
     * The guest shell verifiably round-tripped this session — Setup probe
     * passed or a real shell command completed. Knowledge, not a grant:
     * per-command dialogs continue unless the user separately granted.
     * v0.6.16: a verified round-trip is also the ONLY thing that lifts a
     * dead-shell block — proof the wall is gone, not a guess.
     */
    fun markShellVerified() {
        if (shellVerifiedAtFlag == null) shellVerifiedAtFlag = System.currentTimeMillis()
        shellBlockedReasonFlag = null
    }

    /**
     * v0.6.16: a dispatched command never came back — the guest shell is
     * wedged or its root filesystem is missing. Shell fails fast with the
     * manual fix until a verified round-trip lifts it. First reason wins.
     */
    fun blockShell(reason: String) {
        if (shellBlockedReasonFlag == null) shellBlockedReasonFlag = reason
    }

    /**
     * Record one command executed under the session grant. Called by
     * ShellTool INSTEAD of the per-command dialog — the complete command
     * goes to the audit trail, and the counter the user sees in Setup
     * grows. Audit failures must never block execution (the grant already
     * happened); they are swallowed by the sink installer's own runCatching.
     */
    suspend fun auditAutoRun(command: String) {
        autoRunCountValue++
        auditSink?.let { sink ->
            // A-85: hand-escaping only \\, " and LF left tabs and carriage
            // returns raw in the JSON, which JSON forbids in U+0000..U+001F.
            // Gson writes a valid object for every command string.
            val details = com.google.gson.JsonObject().apply {
                addProperty("command", command)
                addProperty("n", autoRunCountValue)
            }.toString()
            try {
                sink("shell_session_auto", command.take(200), details)
            } catch (e: kotlinx.coroutines.CancellationException) {
                // A STOP is not an audit failure: let the task unwind.
                throw e
            } catch (e: Exception) {
                android.util.Log.w("Vorv/SessionGrants", "session audit row failed: ${e.message}", e)
            }
        }
    }

    // -------------------------------------------------------- prompt line

    /**
     * The LIVE guest-shell status line for the kernel's system prompt — the
     * model reads this instead of guessing. Pure function of the session
     * state; wording pinned by GuestShellStatusTest.
     */
    fun statusLine(): String = when {
        shellBlockedReasonFlag != null ->
            "Linux shell: BLOCKED — a dispatched command never came back, so the guest " +
                "may be wedged. The next shell or linux_run call sends one short probe " +
                "first: if the guest answers, the command runs normally and the block is " +
                "lifted; only if the probe also fails is the shell really unusable. " +
                "So DO call the shell tool when you need it — do not tell the user it is " +
                "broken before the probe has been tried. If the probe fails too, the " +
                "tool says so and names the fix (reboot the phone, or force-stop and " +
                "reopen Vorv)."
        shellVerified && shellAllCommands ->
            "Linux shell: VERIFIED this session (a real command round-tripped). " +
                "The user granted ALL shell commands for this session — run them " +
                "directly; each one is logged and the grant is revocable in Setup."
        shellVerified ->
            "Linux shell: VERIFIED this session (a real command round-tripped) — " +
                "it works. Every command still shows the user a consent dialog first; " +
                "that is normal, not a failure."
        else ->
            "Linux shell: not yet verified this session — it runs inside the app's " +
                "own Linux system. Do NOT claim you cannot access a shell: call the " +
                "shell tool when asked. If the root filesystem is missing it returns " +
                "an honest error naming the exact fix; it never fakes output, and " +
                "neither should you."
    }

    // -------------------------------------------------------------- test

    /** Restore the pristine boot state between tests. */
    fun resetForTest() {
        shellAllCommandsFlag = false
        shellVerifiedAtFlag = null
        autoRunCountValue = 0
        shellBlockedReasonFlag = null
        auditSink = null
    }
}
