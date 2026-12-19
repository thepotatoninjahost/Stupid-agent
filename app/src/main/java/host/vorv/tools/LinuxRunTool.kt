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
            "to inspect results. The user approves the exact command before it runs. Long commands " +
            "should be split so each stays under a minute."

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
        private const val DEFAULT_TIMEOUT_MS = 180_000L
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
                    "Hard limit in milliseconds (default $DEFAULT_TIMEOUT_MS, max $MAX_TIMEOUT_MS).",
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
            // A previous command that never came back means the guest is wedged;
            // retrying cannot fix that (same breaker ShellTool honours).
            SessionGrants.shellBlockedReason?.let { reason ->
                return@withContext fail(ShellTool.blockedShellMessage(reason))
            }

            // #74: a build with no Linux system can never run the command, so
            // check availability BEFORE the consent dialog or session grant.
            if (!guest.isAvailable()) {
                return@withContext fail(
                    "This build carries no Linux system, so there is nothing to run the command on. " +
                        "Do not claim the command ran.",
                )
            }

            val budget = (input.get("timeout_ms")?.asLong ?: DEFAULT_TIMEOUT_MS)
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
            // "Verified" means the technical gate let a command through and it
            // ran. A provision failure returns ok=false with timedOut=false, and
            // marking that verified would open the gate on nothing.
            if (shell.ok) SessionGrants.markShellVerified()
            val header = when {
                shell.ok -> "exit 0"
                shell.timedOut -> "TIMEOUT — stopped after ${budget}ms"
                else -> "exit ${shell.exitCode}"
            }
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
                    shell.timedOut -> "command exceeded its time limit"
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
