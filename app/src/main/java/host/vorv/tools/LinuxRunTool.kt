package host.vorv.tools

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import host.vorv.linux.LinuxSystem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * linux_run — a shell in Vorv's own Linux system.
 *
 * This is the general-purpose capability: install packages, compile in any
 * language the distribution carries, run scripts, keep files between calls.
 * It is not a simulator of a computer; it is one.
 *
 * H-1 (code review, 2026-11): this tool used to run every command with no
 * consent gate at all — `shell` asked, `linux_run` did not, and the model
 * reaches for whichever it likes. It now mirrors `ShellTool`'s gate exactly:
 * the dead-shell breaker first, then the session grant (audited), then the
 * per-command dialog, and fail-closed when the bridge is missing.
 */
class LinuxRunTool(private val guest: GuestShell) : Tool {

    override val name = "linux_run"
    override val description =
        "Run a shell command inside Vorv's own Linux system (Debian 12, on the phone, no root, no " +
            "Termux). 'apt-get install -y' installs packages after 'apt-get update'; there is no apk " +
            "here. The app filesystem persists between calls; files written to " +
            "~ survive. Use it to compile or run code in any language the system can install, and " +
            "to inspect results. The user approves the exact command before it runs. A command may " +
            "run for up to $MAX_TIMEOUT_MS ms (ten minutes); builds and installs legitimately need " +
            "that long, so ask for the time you need with timeout_ms rather than splitting the work " +
            "into pieces that each die at the default."

    /**
     * L-11 (code review, 2026-11-20): the schema promised 600 s while this
     * ceiling was 240 s, so a command the model was told it could run for ten
     * minutes was cut at four. The kernel enforces [timeoutMs]; keeping the
     * tool's own budget strictly below it means the model sees the honest
     * "TIMEOUT — stopped after …" answer instead of a cancelled call.
     */
    override val timeoutMs: Long get() = MAX_TIMEOUT_MS + 30_000L
    override val maxCallsPerTask: Int get() = 40

    companion object {
        /** The longest single command the schema advertises and the budget honours. */
        const val MAX_TIMEOUT_MS = 600_000L

        /** The default budget for an ordinary command. */
        const val DEFAULT_TIMEOUT_MS = 180_000L
    }

    override fun schema() = JsonObject().apply {
        addProperty("type", "object")
        add("properties", JsonObject().apply {
            add("command", JsonObject().apply {
                addProperty("type", "string")
                addProperty("description", "POSIX shell command, e.g. 'apt-get install -y gcc && gcc --version'.")
            })
            add("timeout_ms", JsonObject().apply {
                addProperty("type", "integer")
                addProperty(
                    "description",
                    "Hard limit in milliseconds (default $DEFAULT_TIMEOUT_MS, max $MAX_TIMEOUT_MS). " +
                        "Builds and package installs get $MAX_TIMEOUT_MS by default, because a " +
                        "command that is cut off halfway leaves the tree broken.",
                )
            })
            // The owner reads these five lines before he allows the command.
            add(host.vorv.agent.ConsentPlan.FIELD, host.vorv.agent.ConsentPlan.schema())
        })
        add("required", JsonArray().apply { add("command"); add(host.vorv.agent.ConsentPlan.FIELD) })
    }

    override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult =
        // #135: the guest command blocks for up to ten minutes; Dispatchers.Default
        // is the CPU pool and a stuck command parks one of its threads.
        withContext(Dispatchers.IO) {
            val started = System.currentTimeMillis()
            val command = input.get("command")?.asString?.trim()
            if (command.isNullOrEmpty()) {
                return@withContext fail("command is required")
            }
            // #74: a build with no Linux system can never run the command, so
            // check availability BEFORE the consent dialog or session grant —
            // and before the recovery probe, because a guest that is not
            // packaged at all cannot answer a probe either, and saying
            // "wedged" there would be a lie.
            if (!guest.isAvailable()) {
                return@withContext fail(
                    "This build carries no Linux system, so there is nothing to run the command on. " +
                        "Do not claim the command ran.",
                )
            }

            // A previous command that never came back means the guest MIGHT be
            // wedged. It is not certain: the guest starts a fresh proot for
            // every command, so a guest whose last kill did not take can still
            // answer now. `shell` already proved this with a bounded probe
            // (0.9.93); `linux_run` did not, so the SAME wedged guest left
            // one tool working and the other refusing — and the owner saw
            // "the shell is disabled" after a long build. Probe first, and
            // only refuse when the guest really cannot answer.
            SessionGrants.shellBlockedReason?.let { reason ->
                val recovered = ShellTool.probeGuest(guest)
                if (!recovered) {
                    return@withContext fail(ShellTool.blockedShellMessage(reason))
                }
                // The guest answered: the wall is stale. Lift it so the status
                // line and the prompt tell the truth from here on.
                SessionGrants.markShellVerified()
            }

            // 0.9.95: a build needs the whole ceiling by default, exactly as in
            // `shell`. The owner's screenshot showed a Gradle build inside
            // Vorv's own computer cut off by the default budget; a build that
            // is killed halfway leaves a half-written tree.
            val wantsLongBudget =
                ShellTool.LONG_COMMANDS.any { command.contains(it, ignoreCase = true) }
            val budget = (input.get("timeout_ms")?.asLong
                ?: if (wantsLongBudget) MAX_TIMEOUT_MS else DEFAULT_TIMEOUT_MS)
                .coerceIn(1_000L, MAX_TIMEOUT_MS)

            // H-1: same consent discipline as `shell`, on the COMPLETE command
            // text. The session grant replaces the per-command dialog with an
            // audit row, never with silence.
            if (SessionGrants.shellAllCommands) {
                SessionGrants.auditAutoRun(command)
            } else {
                if (ctx.confirm == null && ctx.decide == null && ctx.decidePlan == null) {
                    return@withContext fail(
                        "User confirmation bridge unavailable — refusing to run linux_run (fail closed).",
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
                        return@withContext fail(noPlanText("the linux_run command"))
                    host.vorv.agent.ConsentDecision.DENIED ->
                        return@withContext fail("User DENIED the linux_run command. Nothing ran. Do not claim it did.")
                    host.vorv.agent.ConsentDecision.NO_ANSWER ->
                        return@withContext fail(noAnswerText("the linux_run command"))
                    is host.vorv.agent.ConsentDecision.FAILED ->
                        return@withContext fail(consentFailureText(decision.reason, "the linux_run command"))
                }
            }

            val shell = try {
                guest.run(command, budget, emptyList(), "/root")
            } catch (e: kotlinx.coroutines.CancellationException) {
                // 0.9.51 STOP: a cancelled command is a stop, not a dead shell.
                throw e
            } catch (e: Exception) {
                // The dispatch never came back: this is the wedge the dead-shell
                // wall exists for (#6), so arm it rather than retrying.
                SessionGrants.blockShell("the Linux dispatch failed: ${e.message ?: e.javaClass.simpleName}")
                return@withContext fail(
                    "The command could not be dispatched to the Linux system: ${e.message}. " +
                        "Nothing ran.",
                )
            }
            // A negative code means nothing ran: provisioning failed, the egress
            // guard refused, proot was missing. That is "never ran", not
            // "exited with code -1", and it does NOT prove the shell works.
            if (!shell.timedOut && shell.exitCode < 0) {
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
            val header = when {
                shell.ok -> "exit 0"
                shell.timedOut -> "TIMEOUT — stopped after ${budget}ms"
                else -> "exit ${shell.exitCode}"
            }
            // A command that RAN proves the guest works, even when it failed:
            // a non-zero exit is still a real answer from a real shell. Only a
            // command that never ran (negative code) proves nothing.
            if (!shell.timedOut && shell.exitCode >= 0) SessionGrants.markShellVerified()
            val output = shell.output.trim()
            // Same honest cap the shell tool uses: a cut-off transcript says so.
            val shown = capWithMarker(output, 12_000)
            ToolResult(
                ok = shell.ok,
                output = if (shown.isEmpty()) "$header\n(no output)" else "$header\n$shown",
                durationMs = System.currentTimeMillis() - started,
                exitCode = if (shell.ok) 0 else shell.exitCode,
                error = when {
                    shell.ok -> null
                    // The process is gone — that is known. Whether the command
                    // had already done its work is NOT, so say both things
                    // instead of calling it a plain failure.
                    shell.timedOut -> ShellTool.timeoutMessage(budget, MAX_TIMEOUT_MS)
                    else -> "command failed with exit ${shell.exitCode}"
                },
                // The guest keeps its pipes apart; the model gets the real
                // stderr, capped like stdout.
                stderr = capWithMarker(shell.error.orEmpty().trimEnd(), 12_000),
                citation = Citation("exec", "linux_run", "ran inside Vorv's Linux system"),
            )
        }

    private fun fail(message: String) = ToolResult(
        ok = false, output = "", durationMs = 0, error = message, stderr = message,
    )
}
