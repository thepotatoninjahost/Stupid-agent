package host.vorv.tools

import android.content.Context
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * crash_logs — Vorv reading its OWN crash evidence.
 *
 * Field finding (night session 2026-11-08, screen recording 20:32): after a
 * real crash the user asked "did you see the crash report?" and Vorv answered
 * "I don't have any crash report information" — tagged [uncited], because
 * not a single tool could reach the app's own crash artifacts:
 *
 *   - CrashReportWorker writes Java crash reports to
 *     getExternalFilesDir/crash_logs/ — file_* tools only see the SAF
 *     workspace, never the app's private dirs.
 *   - WatchdogService writes crash detections to getExternalFilesDir/watchdog/
 *     — same blindness.
 *   - BootTracer holds the boot breadcrumbs — internal only.
 *
 * So the model's "I don't have it" was the literal truth of a blind agent.
 * The honest fix is not a better prompt — it is EYES. This tool lists and
 * reads exactly those artifacts, so "did you see the crash report?" becomes
 * a tool call instead of a shrug.
 *
 * Paths are relative to getExternalFilesDir(null):
 *   crash_logs/<file>.txt   — Java crash reports (CrashReportWorker), incl.
 *                             synthesized native-crash reports
 *   watchdog/<file>.txt     — watchdog crash detections (heartbeat + traces)
 *   boot_trace_current      — the CURRENT boot's breadcrumb trace
 *   boot_trace_previous     — the PREVIOUS boot's trace (virtual: the
 *                             section before the latest BOOT_STARTED marker)
 */
class CrashLogsTool(private val appContext: Context) : Tool {

    override val name = "crash_logs"
    override val description =
        "List or read Vorv's OWN crash and boot evidence: Java crash reports (crash_logs/), " +
            "watchdog crash detections (watchdog/), and boot traces (boot_trace_current, " +
            "boot_trace_previous). For ANY question about Vorv crashing, restarting, or " +
            "misbehaving — check this BEFORE saying you don't have the information. " +
            "action=list returns paths; action=read returns a file's content."

    override fun schema() = JsonObject().apply {
        addProperty("type", "object")
        add("properties", JsonObject().apply {
            add("action", JsonObject().apply {
                addProperty("type", "string")
                addProperty("description", "'list' (see what exists) or 'read' (open one path)")
            })
            add("path", JsonObject().apply {
                addProperty("type", "string")
                addProperty("description", "A path from action=list, e.g. 'crash_logs/crash_2026-11-08_01-23-45-123pid1234.txt' or 'boot_trace_previous'")
            })
            // A-77: a long report is read in parts. The old truncation message
            // pointed at shell/python, which cannot reach this folder.
            add("offset", JsonObject().apply {
                addProperty("type", "integer")
                addProperty("description", "Character offset to start at. Default 0; the truncation message gives the next offset.")
            })
            add("limit", JsonObject().apply {
                addProperty("type", "integer")
                addProperty("description", "Max characters to return. Default $MAX_READ_CHARS, at most $MAX_READ_LIMIT.")
            })
        })
        add("required", com.google.gson.JsonArray().apply { add("action") })
    }

    override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult = withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        val action = input.get("action")?.asString?.trim()?.lowercase()
            ?: return@withContext ToolResult(ok = false, output = "", error = "missing action ('list' or 'read')", durationMs = System.currentTimeMillis() - t0)

        when (action) {
            "list" -> list(t0)
            "read" -> {
                val path = input.get("path")?.asString?.trim()
                // A-77: offsets and a caller-chosen limit, so the rest of a
                // long tombstone is reachable through this same tool.
                val offset = (input.get("offset")?.takeIf { !it.isJsonNull }?.asInt ?: 0)
                    .coerceAtLeast(0)
                val limit = (input.get("limit")?.takeIf { !it.isJsonNull }?.asInt ?: MAX_READ_CHARS)
                    .coerceIn(1, MAX_READ_LIMIT)
                if (path.isNullOrBlank()) {
                    ToolResult(ok = false, output = "", error = "read needs a path from action=list", durationMs = System.currentTimeMillis() - t0)
                } else {
                    read(path, t0, offset, limit)
                }
            }
            else -> ToolResult(ok = false, output = "", error = "unknown action '$action' — use 'list' or 'read'", durationMs = System.currentTimeMillis() - t0)
        }
    }

    private fun list(t0: Long): ToolResult {
        val extDir = appContext.getExternalFilesDir(null)
            ?: return ToolResult(ok = false, output = "", error = "external files dir unavailable", durationMs = System.currentTimeMillis() - t0)

        val sb = StringBuilder()
        sb.appendLine("Vorv crash & boot evidence (paths for action=read):")

        val crashDir = File(extDir, "crash_logs")
        val reports = crashDir.listFiles()
            ?.filter { it.isFile }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()
        if (reports.isEmpty()) {
            sb.appendLine("  crash_logs/ — (no Java crash reports)")
        } else {
            sb.appendLine("  crash_logs/ — ${reports.size} report(s), newest first:")
            reports.take(MAX_LIST).forEach {
                sb.appendLine("    crash_logs/${it.name}  (${it.length()} bytes, ${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US).format(java.util.Date(it.lastModified()))})")
            }
            if (reports.size > MAX_LIST) sb.appendLine("    …(${reports.size - MAX_LIST} older omitted)")
        }

        val wdDir = File(extDir, "watchdog")
        val wd = wdDir.listFiles()
            ?.filter { it.isFile && it.name.startsWith("crash_detected") }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()
        if (wd.isEmpty()) {
            sb.appendLine("  watchdog/ — (no watchdog crash detections)")
        } else {
            sb.appendLine("  watchdog/ — ${wd.size} detection(s), newest first:")
            wd.take(MAX_LIST).forEach {
                sb.appendLine("    watchdog/${it.name}  (${it.length()} bytes, ${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US).format(java.util.Date(it.lastModified()))})")
            }
            if (wd.size > MAX_LIST) sb.appendLine("    …(${wd.size - MAX_LIST} older omitted)")
        }

        val patches = host.vorv.watchdog.HotPatcher.loadLog(appContext)
        if (patches.isEmpty()) {
            sb.appendLine("  hotpatch/load_log.json — (no patch has ever been considered on this install)")
        } else {
            sb.appendLine("  hotpatch/load_log.json — last ${patches.size} patch outcome(s):")
            patches.takeLast(MAX_LIST).forEach { sb.appendLine("    $it") }
        }

        sb.appendLine("  boot_trace_previous  — previous boot's breadcrumbs (null after a clean shutdown)")
        sb.appendLine("  boot_trace_current   — current boot's breadcrumbs")

        val newest = reports.firstOrNull()?.let { "  Newest crash: ${it.name}" }
            ?: wd.firstOrNull()?.let { "  Newest detection: ${it.name}" }
            ?: "  No crash artifacts on disk — if a crash was observed, it left no Java stack (native crash or process kill)."
        sb.appendLine(newest)

        return ToolResult(
            ok = true,
            output = sb.toString().trim(),
            durationMs = System.currentTimeMillis() - t0,
            citation = Citation("file", "crash_logs", "crash evidence"),
        )
    }

    private fun read(path: String, t0: Long, offset: Int, limit: Int): ToolResult {
        val extDir = appContext.getExternalFilesDir(null)
            ?: return ToolResult(ok = false, output = "", error = "external files dir unavailable", durationMs = System.currentTimeMillis() - t0)

        // Virtual entries first — they are not files on disk in their own right.
        when (path.trim('/')) {
            "boot_trace_current" -> {
                val trace = host.vorv.BootTracer.readTrace(appContext)
                return ToolResult(
                    ok = true,
                    output = trace.ifBlank { "(current boot trace is empty)" },
                    durationMs = System.currentTimeMillis() - t0,
                    citation = Citation("file", "boot_trace_current", "boot trace"),
                )
            }
            "boot_trace_previous" -> {
                val trace = host.vorv.BootTracer.readPreviousTrace(appContext)
                return if (trace.isNullOrBlank()) {
                    ToolResult(ok = false, output = "", error = "No previous boot trace — either first boot or the previous boot shut down cleanly", durationMs = System.currentTimeMillis() - t0)
                } else {
                    ToolResult(
                        ok = true,
                        output = trace,
                        durationMs = System.currentTimeMillis() - t0,
                        citation = Citation("file", "boot_trace_previous", "previous boot trace"),
                    )
                }
            }
        }

        // A-76: real files ONLY inside crash_logs/ or watchdog/, checked on the
        // RESOLVED path. The old order tested the allow-list on the raw string
        // before canonicalisation: `crash_logs/../healer/x` passed it, and the
        // resolved file was outside both roots. Reject any ".." segment first,
        // then require the canonical target to sit under one of the two
        // canonical roots by path component (a sibling with a shared name
        // prefix is not a descendant).
        val rel = path.trim('/')
        val traversal = rel.split('/').any { it == ".." }
        // canonicalFile can throw (I/O, permissions). That is a real failure:
        // report it by name instead of turning it into "not a readable path".
        val target = try {
            File(extDir, rel).canonicalFile
        } catch (e: Exception) {
            return ToolResult(ok = false, output = "", error = "Could not resolve that crash path: ${e.message ?: e.javaClass.simpleName}", durationMs = System.currentTimeMillis() - t0)
        }
        val roots = try {
            listOf("crash_logs", "watchdog").map { File(extDir, it).canonicalFile }
        } catch (e: Exception) {
            return ToolResult(ok = false, output = "", error = "Could not resolve the crash evidence folders: ${e.message ?: e.javaClass.simpleName}", durationMs = System.currentTimeMillis() - t0)
        }
        val underAllowedRoot = roots.any { root -> target.toPath().startsWith(root.toPath()) }
        if (traversal || !underAllowedRoot || !target.isFile) {
            return ToolResult(ok = false, output = "", error = "Not a readable crash path: $path (use action=list to see valid paths)", durationMs = System.currentTimeMillis() - t0)
        }
        val file = target

        return try {
            // F-12: read with the cap, do not read a whole tombstone into
            // memory and then throw most of it away.
            val (content, clipped) = file.bufferedReader().use { r ->
                var left = offset.toLong()
                while (left > 0) {
                    val skipped = r.skip(left)
                    if (skipped <= 0) break
                    left -= skipped
                }
                if (left > 0) {
                    return@use "" to false
                }
                val buf = CharArray(limit)
                var filled = 0
                while (filled < limit) {
                    val n = r.read(buf, filled, limit - filled)
                    if (n < 0) break
                    filled += n
                }
                // One more character tells us whether anything was left.
                String(buf, 0, filled) to (r.read() >= 0)
            }
            val total = file.length()
            ToolResult(
                ok = true,
                output = if (clipped) {
                    content + "\n…(truncated: $limit chars from offset $offset of a ${total}-byte file — " +
                        "call crash_logs action=read path=$rel offset=${offset + content.length} for the next part)"
                } else content,
                durationMs = System.currentTimeMillis() - t0,
                citation = Citation("file", rel, "crash report"),
            )
        } catch (e: Exception) {
            ToolResult(ok = false, output = "", error = "Read failed: ${e.message}", durationMs = System.currentTimeMillis() - t0)
        }
    }

    private companion object {
        const val MAX_LIST = 20
        const val MAX_READ_CHARS = 50_000
        const val MAX_READ_LIMIT = 200_000
    }
}
