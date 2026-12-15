package host.vorv.tools

import android.content.Context
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import host.vorv.linux.LinuxSystem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * shell — run commands in Vorv's own Linux system.
 *
 * The guest is [LinuxSystem]: a real Debian 12 userland under proot, inside this
 * app, needing no root, no Termux and no other installed app. The tool returns
 * the REAL exit code, stdout and stderr; when the guest is missing or a
 * command overruns its limit it says exactly that and never invents output.
 *
 * The user's workspace is bound into the guest at [GUEST_WORKSPACE] when the
 * folder is on primary storage, so what the shell writes is the same folder the
 * file tools and the user see — no output round-trip through SAF.
 *
 * Consent is unchanged from the previous implementation: the user approves the
 * COMPLETE command text before it runs (fail-closed when the bridge is absent),
 * and the session grant replaces the per-command dialog with an audit record.
 */
class ShellTool(
    private val guest: GuestShell,
    private val appContext: Context,
) : Tool {

    override val name = "shell"

    override val description =
        "Run a shell command inside Vorv's own Linux system (Debian 12, on this phone, no root " +
            "and no Termux) and get the REAL stdout, stderr and exit code. This IS a full Linux " +
            "environment with a package manager: install software with 'apt-get install -y <name>' " +
            "after 'apt-get update' (e.g. apt-get update && apt-get install -y gcc git nodejs) — " +
            "NEVER claim it cannot install tools. There is no apk on this system. ALWAYS " +
            "call this tool for anything involving the shell, compiling, installing software, or " +
            "running commands on this device. Never claim you have no shell without calling this " +
            "first; if something is missing it returns an honest error naming the fix. When the " +
            "granted workspace folder lives on the phone's primary storage it is visible at " +
            GUEST_WORKSPACE + "; a folder on an SD card or a cloud provider is NOT bound (the " +
            "working directory is then /root), so list before relying on it. The internet is reachable only " +
            "through Vorv's guarded egress proxy: proxy-aware tools such as apt, git and curl work, " +
            "but private, loopback and cloud-metadata addresses are refused with a 403 naming the " +
            "reason, and raw sockets, UDP and tools that ignore proxy settings are not covered."

    override val timeoutMs: Long get() = 300_000L
    override val maxCallsPerTask: Int get() = 10

    override fun schema() = JsonObject().apply {
        addProperty("type", "object")
        add("properties", JsonObject().apply {
            add("command", JsonObject().apply {
                addProperty("type", "string")
                addProperty("description", "POSIX shell command to run, e.g. 'apt-get update && apt-get install -y gcc'.")
            })
            add("cwd", JsonObject().apply {
                addProperty("type", "string")
                addProperty("description", "Optional working directory. Default: $GUEST_WORKSPACE when the " +
                    "granted folder is on primary storage and therefore bound, otherwise /root.")
            })
            add("timeout_ms", JsonObject().apply {
                addProperty("type", "integer")
                addProperty("description", "Optional per-command timeout in milliseconds, 1000-120000; " +
                    "default 60000. Builds and package installs can legitimately need more — say so " +
                    "with a higher value instead of letting the command die at the default.")
            })
            // The owner reads these five lines before he allows the command.
            add(host.vorv.agent.ConsentPlan.FIELD, host.vorv.agent.ConsentPlan.schema())
        })
        add("required", JsonArray().apply { add("command"); add(host.vorv.agent.ConsentPlan.FIELD) })
    }

    override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult = withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        fun fail(message: String) = ToolResult(
            ok = false, output = "", error = message, durationMs = System.currentTimeMillis() - t0,
        )

        val command = input.get("command")?.takeIf { !it.isJsonNull }?.asString
            ?: return@withContext fail("missing command")

        // A previous command that never returned at all means the guest itself is
        // wedged; retrying cannot fix that, so stop instead of burning the budget.
        SessionGrants.shellBlockedReason?.let { reason -> return@withContext fail(blockedShellMessage(reason)) }

        // #74: a build with no Linux system can never run the command, so the
        // owner must not be asked to approve one first. Test availability
        // BEFORE the consent dialog (and before the session grant's audit).
        if (!guest.isAvailable()) {
            return@withContext fail(
                "This build carries no Linux system, so there is nothing to run the command on. " +
                    "Install a build packaged with tools/forge/fetch-linux.sh — do not claim the " +
                    "command ran.",
            )
        }

        // A-26: a non-numeric timeout_ms used to throw NumberFormatException
        // out of run(). A bad value now means "use the default".
        val requestedMs = input.get("timeout_ms")?.takeIf { !it.isJsonNull }
        val parsedMs = try {
            requestedMs?.asInt
        } catch (e: RuntimeException) {
            null
        }
        val timeoutMs = (parsedMs ?: 60_000).coerceIn(1_000, 120_000)

        if (SessionGrants.shellAllCommands) {
            SessionGrants.auditAutoRun(command)
        } else {
            if (ctx.confirm == null && ctx.decide == null && ctx.decidePlan == null) {
                return@withContext fail(
                    "User confirmation bridge unavailable — refusing to run shell commands (fail closed).",
                )
            }
            val plan = host.vorv.agent.ConsentPlan.parse(input.get(host.vorv.agent.ConsentPlan.FIELD))
            when (
                val decision = ctx.askConsent(
                    plan = plan,
                    rawLabel = "the exact command",
                    rawDetail = command,
                    offerSessionGrant = true,
                )
            ) {
                host.vorv.agent.ConsentDecision.ALLOWED -> Unit
                host.vorv.agent.ConsentDecision.UNEXPLAINED ->
                    return@withContext fail(noPlanText("the shell command"))
                host.vorv.agent.ConsentDecision.DENIED ->
                    return@withContext fail("User DENIED the shell command. Nothing ran. Do not claim it did.")
                host.vorv.agent.ConsentDecision.NO_ANSWER ->
                    return@withContext fail(noAnswerText("the shell command"))
                is host.vorv.agent.ConsentDecision.FAILED ->
                    return@withContext fail(consentFailureText(decision.reason, "the shell command"))
            }
        }

        val rawWorkspace = ctx.workspaceUri?.takeIf { it.isNotBlank() }?.let { SafPaths.rawWorkspacePath(it) }
        val binds = rawWorkspace?.let { listOf(it to GUEST_WORKSPACE) } ?: emptyList()
        val workDir = input.get("cwd")?.takeIf { !it.isJsonNull }?.asString?.takeIf { it.isNotBlank() }
            ?: if (rawWorkspace != null) GUEST_WORKSPACE else "/root"

        val shell = try {
            guest.run(command, timeoutMs.toLong(), binds, workDir)
        } catch (e: kotlinx.coroutines.CancellationException) {
            // 0.9.51 STOP: a cancelled shell is a stop, not a dead shell.
            throw e
        } catch (e: Exception) {
            // #6 (code review, 2026-11-20): this is "the dispatch never came
            // back" — the one case the dead-shell wall exists for. Until now
            // nothing in production ever armed it, so the fail-fast guard in
            // this file, the Setup card and the BLOCKED prompt line all
            // described a state the app could not reach.
            SessionGrants.blockShell("the shell dispatch failed: ${e.message ?: e.javaClass.simpleName}")
            return@withContext fail(
                "shell could not start inside the Linux system: ${e.message}. Nothing ran. " +
                    blockedShellMessage(SessionGrants.shellBlockedReason ?: "the dispatch failed"),
            )
        }

        if (shell.timedOut) {
            // The process is gone — that is known. Whether the command had already
            // done its work is not, so say both things.
            return@withContext ToolResult(
                ok = false, output = shell.output,
                error = timeoutMessage(timeoutMs.toLong()),
                durationMs = System.currentTimeMillis() - t0,
                exitCode = -1,
                stderr = shell.error.orEmpty(),
            )
        }

        // A negative code means nothing ran: provisioning failed, the egress
        // guard refused, proot was missing. That is "never ran", not "exited
        // with code -1", and it does NOT prove the shell works.
        if (shell.exitCode < 0) {
            val said = listOf(shell.output, shell.error.orEmpty())
                .filter { it.isNotBlank() }.joinToString("\n").trim()
            return@withContext fail(
                if (said.isBlank()) {
                    "The command never ran inside the Linux system, and the guest gave no reason."
                } else {
                    "The command never ran inside the Linux system:\n$said"
                },
            )
        }

        // Only a command that actually ran proves the shell works; a non-zero
        // exit still proves it ran, so the gate opens on real exit codes.
        SessionGrants.markShellVerified()
        val out = capWithMarker(shell.output.trimEnd(), MAX_OUTPUT_CHARS)
        ToolResult(
            ok = shell.exitCode == 0,
            output = out.ifBlank { if (shell.exitCode == 0) "(no output)" else "" },
            stderr = capWithMarker(shell.error.orEmpty().trimEnd(), MAX_OUTPUT_CHARS),
            exitCode = shell.exitCode,
            error = if (shell.exitCode != 0) "command exited with code ${shell.exitCode}" else null,
            durationMs = System.currentTimeMillis() - t0,
            citation = Citation("exec", ctx.taskId, "shell iter ${ctx.iteration}"),
        )
    }

    companion object {
        /** Where the user's workspace folder appears inside the guest. */
        const val GUEST_WORKSPACE = "/workspace"

        const val MAX_OUTPUT_CHARS = 100_000

        /** The wall when the guest never returns at all. Names the one real fix. */
        internal fun blockedShellMessage(reason: String): String =
            "Shell is disabled for the rest of this session ($reason). The Linux system stopped " +
                "answering, and retrying the same call cannot fix that. Do NOT call shell again. " +
                "Tell the user to reboot the phone (or force-stop and reopen Vorv) — the guest is " +
                "recreated on the next command, which re-enables shell automatically."

        /** Honest timeout: what is known, what is not, and the lever. */
        internal fun timeoutMessage(timeoutMs: Long): String =
            "The command was stopped after ${timeoutMs / 1000}s and produced no final result. " +
                "It may have finished its work before being stopped — that is UNKNOWN, so do not " +
                "claim it succeeded or failed. If it legitimately needs longer (builds, package " +
                "installs), retry with timeout_ms=120000, or split it into smaller steps."

        // #83: CappedRead/readCapped used to live here and nothing called them;
        // the real cap already lives in LinuxSystem.drainCapped (the stream is
        // bounded while it is read) and [capWithMarker] announces the final
        // truncation. Dead policy code is deleted rather than left to imply an
        // enforcement that does not exist.
    }
}
