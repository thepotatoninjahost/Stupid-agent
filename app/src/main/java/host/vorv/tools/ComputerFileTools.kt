package host.vorv.tools

import android.content.Context
import com.google.gson.JsonObject
import host.vorv.agent.ConsentDecision
import host.vorv.agent.ConsentPlan
import host.vorv.project.ComputerFiles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The second place the reader can see: Vorv's own computer.
 *
 * The same tools read both places — one input field, `place`, names which one,
 * and every answer starts with a label carrying the real path. Reading never
 * asks. Writing is a change to Vorv's own computer, so it carries the model's
 * five-line plan through the same consent bridge as every other risky action.
 */
internal const val PLACE_PHONE = "phone"
internal const val PLACE_COMPUTER = "computer"

/** Which side a tool call names. Anything not "computer" is today's phone side. */
internal fun computerPlace(input: JsonObject): Boolean =
    input.get("place")?.takeIf { it.isJsonPrimitive }?.asString?.trim()
        ?.equals(PLACE_COMPUTER, ignoreCase = true) == true

/** The path asked for, or the computer's home. */
private fun computerPath(input: JsonObject): String =
    input.get("path")?.takeIf { it.isJsonPrimitive }?.asString?.trim()
        ?.takeIf { it.isNotEmpty() } ?: ComputerFiles.HOME

private fun filesFor(appContext: Context): ComputerFiles =
    ComputerFiles.forApp(appContext.filesDir)

internal fun computerListResult(
    appContext: Context,
    input: JsonObject,
    t0: Long,
): ToolResult {
    val files = filesFor(appContext)
    val path = computerPath(input)
    val label = files.label(path)
    val note = files.note()
    if (note != null) {
        // Not an error and not an empty screen: the line says why, and the
        // phone side still answers its own call.
        return ToolResult(ok = true, output = "$label\n$note", durationMs = System.currentTimeMillis() - t0)
    }
    val entries = files.list(path)
    if (entries.isEmpty()) {
        return ToolResult(
            ok = true,
            output = "$label\n(empty folder)",
            durationMs = System.currentTimeMillis() - t0,
        )
    }
    val text = StringBuilder(label).append('\n')
    entries.forEach { e ->
        if (e.isDir) {
            text.appendLine("[dir] ${e.path}/")
        } else {
            text.appendLine("      ${e.path} (${fileSizeLabel(e.sizeBytes)})")
        }
    }
    if (entries.size >= ComputerFiles.MAX_ENTRIES) {
        text.appendLine(
            "…(listing truncated at ${ComputerFiles.MAX_ENTRIES} entries — list a " +
                "subfolder for the rest)"
        )
    }
    return ToolResult(
        ok = true,
        output = text.toString().trim(),
        durationMs = System.currentTimeMillis() - t0,
        citation = Citation("file", "computer:$path", "Vorv's computer: $path"),
    )
}

internal fun computerReadResult(
    appContext: Context,
    input: JsonObject,
    t0: Long,
): ToolResult {
    val files = filesFor(appContext)
    val path = computerPath(input)
    files.note()?.let { note ->
        return ToolResult(
            ok = false,
            output = "",
            error = "${files.label(path)} — $note",
            durationMs = System.currentTimeMillis() - t0,
        )
    }
    val content = when (val outcome = files.readOutcome(path)) {
        is ComputerFiles.ReadOutcome.Text -> outcome.text
        ComputerFiles.ReadOutcome.NotFound -> return ToolResult(
            ok = false,
            output = "",
            error = "File not found in Vorv's computer: $path",
            durationMs = System.currentTimeMillis() - t0,
        )
        is ComputerFiles.ReadOutcome.Failed -> return ToolResult(
            ok = false,
            output = "",
            error = "Could not read ${files.label(path)}: ${outcome.reason}",
            durationMs = System.currentTimeMillis() - t0,
        )
    }
    val output = if (content.length > MAX_COMPUTER_OUTPUT_CHARS) {
        content.take(MAX_COMPUTER_OUTPUT_CHARS) +
            "\n…(truncated at $MAX_COMPUTER_OUTPUT_CHARS chars — file_read caps single reads)"
    } else content
    return ToolResult(
        ok = true,
        output = "${files.label(path)}\n\n$output",
        durationMs = System.currentTimeMillis() - t0,
        citation = Citation("file", "computer:$path", "Vorv's computer: $path"),
    )
}

internal suspend fun computerWriteResult(
    appContext: Context,
    input: JsonObject,
    ctx: ToolContext,
    t0: Long,
): ToolResult = withContext(Dispatchers.IO) {
    val files = filesFor(appContext)
    val path = computerPath(input)
    val content = input.get("content")?.takeIf { it.isJsonPrimitive }?.asString
        ?: return@withContext ToolResult(
            ok = false, output = "", error = "missing content",
            durationMs = System.currentTimeMillis() - t0,
        )
    files.note()?.let { note ->
        return@withContext ToolResult(
            ok = false, output = "",
            error = "${files.label(path)} — $note",
            durationMs = System.currentTimeMillis() - t0,
        )
    }
    val target = files.resolve(path)
        ?: return@withContext ToolResult(
            ok = false, output = "",
            error = "That path leaves Vorv's computer: $path",
            durationMs = System.currentTimeMillis() - t0,
        )
    // docs/RULES.md: a change on Vorv's own computer is a risky action and
    // carries the model's five plain lines, exactly like a shell command.
    val plan = ConsentPlan.parse(input.get(ConsentPlan.FIELD))
        ?: return@withContext ToolResult(
            ok = false, output = "",
            error = noPlanText("the write into Vorv's computer"),
            durationMs = System.currentTimeMillis() - t0,
        )
    val decision = try {
        ctx.askConsent(plan, "file", "file: $path (Vorv's computer)")
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        ConsentDecision.FAILED(e.message ?: e.javaClass.simpleName)
    }
    when (decision) {
        ConsentDecision.ALLOWED -> Unit
        ConsentDecision.DENIED -> return@withContext ToolResult(
            ok = false, output = "", error = "User DENIED the write. Nothing was written.",
            durationMs = System.currentTimeMillis() - t0,
        )
        ConsentDecision.NO_ANSWER -> return@withContext ToolResult(
            ok = false, output = "", error = noAnswerText("the write into Vorv's computer"),
            durationMs = System.currentTimeMillis() - t0,
        )
        ConsentDecision.UNEXPLAINED -> return@withContext ToolResult(
            ok = false, output = "", error = noPlanText("the write into Vorv's computer"),
            durationMs = System.currentTimeMillis() - t0,
        )
        is ConsentDecision.FAILED -> return@withContext ToolResult(
            ok = false, output = "",
            error = consentFailureText(decision.reason, "the write into Vorv's computer"),
            durationMs = System.currentTimeMillis() - t0,
        )
    }
    return@withContext try {
        target.parentFile?.mkdirs()
        target.writeText(content)
        ToolResult(
            ok = true,
            output = "${files.label(path)}\nWrote ${content.length} chars.",
            durationMs = System.currentTimeMillis() - t0,
            citation = Citation("file", "computer:$path", "Vorv's computer: $path"),
        )
    } catch (e: Exception) {
        ToolResult(
            ok = false, output = "",
            error = "Write failed on Vorv's computer: ${e.message ?: e.javaClass.simpleName}",
            durationMs = System.currentTimeMillis() - t0,
        )
    }
}

/** One on-device reply's worth of a computer file, same cap idea as the phone side. */
internal const val MAX_COMPUTER_OUTPUT_CHARS = 50_000
