package host.vorv.tools

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * A-15: `TreeDocumentFile.listFiles()` and `findFile()` catch a provider
 * failure themselves (they log "Failed query" and return an empty array or
 * null), so a revoked grant used to look like an empty folder or a missing
 * file, while `createFile`/`createDirectory` failures escaped `run()`
 * entirely. Every SAF call now runs inside [workspaceCall], and the
 * swallowed-query cases probe the folder first with
 * [requireWorkspaceReachable].
 */
internal inline fun workspaceCall(t0: Long, block: () -> ToolResult): ToolResult =
    try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: SecurityException) {
        workspaceAccessLost(t0, e)
    } catch (e: IllegalStateException) {
        workspaceAccessLost(t0, e)
    }

internal fun workspaceAccessLost(t0: Long, e: Exception): ToolResult = ToolResult(
    ok = false,
    output = "",
    error = "Workspace access was lost (${e.javaClass.simpleName}" +
        (e.message?.let { ": $it" } ?: "") + "). The folder grant may have been revoked or " +
        "the device restarted — ask the user to open the Files tab and pick the folder again.",
    durationMs = System.currentTimeMillis() - t0,
)

/**
 * A-15: ask the provider one direct question about [folder]. Returns normally
 * when the folder is reachable; throws [SecurityException] when the grant is
 * gone, which [workspaceCall] turns into an honest failed result.
 */
internal fun requireWorkspaceReachable(context: Context, folder: DocumentFile) {
    val cursor = context.contentResolver.query(
        folder.uri,
        arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID),
        null,
        null,
        null,
    ) ?: throw SecurityException("the workspace folder no longer answers")
    cursor.use {
        if (!it.moveToFirst()) throw SecurityException("the workspace folder no longer answers")
    }
}

/**
 * file_list — recursive list of files in the SAF-granted workspace.
 */
class FileListTool(private val appContext: Context) : Tool {
    override val name = "file_list"
    override val description = "List files in the user's granted workspace folder. Returns relative paths + sizes. Use before reading or writing files."

    override fun schema() = JsonObject().apply {
        addProperty("type", "object")
        add("properties", JsonObject().apply {
            add("path", JsonObject().apply {
                addProperty("type", "string")
                addProperty("description", "Subdirectory to list, or empty for root. e.g. '' or 'src/'")
            })
        })
        add("required", com.google.gson.JsonArray().apply { add("path") })
    }

    override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult = withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        workspaceCall(t0) {
            if (ctx.workspaceUri.isNullOrBlank()) {
                return@withContext ToolResult(ok = false, output = "", error = "No workspace granted. Ask user to open Files tab and pick a folder.", durationMs = System.currentTimeMillis() - t0)
            }
            // A-18: an explicit JSON null is not "the root"; JsonNull throws.
            val sub = input.get("path")?.takeIf { !it.isJsonNull }?.asString ?: ""
            val root = DocumentFile.fromTreeUri(appContext, Uri.parse(ctx.workspaceUri))
                ?: return@withContext ToolResult(ok = false, output = "", error = "Invalid workspace URI", durationMs = System.currentTimeMillis() - t0)

            val target = if (sub.isBlank()) root else navigate(root, sub)
                ?: return@withContext ToolResult(ok = false, output = "", error = "Path not found: $sub", durationMs = System.currentTimeMillis() - t0)

            val listing = StringBuilder()
            val budget = ListBudget()
            listBounded(target, "", listing, budget)
            // A-15: listFiles() hides a provider failure and returns an empty
            // array, so an empty listing is only believed after the folder
            // itself answers a direct query.
            if (budget.entries == 0) requireWorkspaceReachable(appContext, target)
            // M10: an honest truncation note — the model must KNOW the listing
            // is partial and can ask for subfolders individually.
            listTruncationNote(budget)?.let { listing.appendLine(it) }

            ToolResult(
                ok = true,
                output = if (listing.isEmpty()) "(empty folder)" else listing.toString().trim(),
                durationMs = System.currentTimeMillis() - t0,
                citation = Citation("file", ctx.workspaceUri, "workspace"),
            )
        }
    }

    private fun navigate(root: DocumentFile, path: String): DocumentFile? {
        var current = root
        for (segment in path.trim('/').split('/').filter { it.isNotBlank() }) {
            current = current.findFile(segment) ?: return null
        }
        return current
    }
}

/**
 * file_read — read a file's content from the workspace.
 */
class FileReadTool(private val appContext: Context) : Tool {
    override val name = "file_read"
    override val description = "Read text content of a file in the workspace. Returns the content. Fails if path doesn't exist (do NOT guess — try, then adapt)."

    override fun schema() = JsonObject().apply {
        addProperty("type", "object")
        add("properties", JsonObject().apply {
            add("path", JsonObject().apply {
                addProperty("type", "string")
                addProperty("description", "Relative path inside workspace, e.g. 'src/index.ts'")
            })
        })
        add("required", com.google.gson.JsonArray().apply { add("path") })
    }

    override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult = withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        workspaceCall(t0) {
            if (ctx.workspaceUri.isNullOrBlank()) {
                return@withContext ToolResult(ok = false, output = "", error = "No workspace granted.", durationMs = System.currentTimeMillis() - t0)
            }
            // A-18: JsonNull must read as missing, not throw out of run().
            val path = input.get("path")?.takeIf { !it.isJsonNull }?.asString
                ?: return@withContext ToolResult(ok = false, output = "", error = "missing path", durationMs = System.currentTimeMillis() - t0)
            val root = DocumentFile.fromTreeUri(appContext, Uri.parse(ctx.workspaceUri))
                ?: return@withContext ToolResult(ok = false, output = "", error = "Invalid workspace URI", durationMs = System.currentTimeMillis() - t0)

            val file = navigate(root, path)
            if (file == null || !file.isFile) {
                // A-15: findFile() returns null for a swallowed provider
                // failure too; a revoked grant must not be reported as a
                // missing file.
                requireWorkspaceReachable(appContext, root)
                return@withContext ToolResult(ok = false, output = "", error = "File not found: $path", durationMs = System.currentTimeMillis() - t0)
            }

            try {
                appContext.contentResolver.openInputStream(file.uri)?.use { stream ->
                    // A-16: the old loop counted decoded CHARS against a
                    // byte-named cap, so a UTF-8 file could read ~4x the limit.
                    // readCappedUtf8 counts real bytes and trims a split tail.
                    // A 500 MB log still cannot OOM the process.
                    val content = readCappedUtf8(stream, MAX_READ_BYTES)
                    // M-1 (code review, 2026-11): the output cap must announce
                    // itself — the old silent take() handed the model 50 000
                    // chars of a longer file with no sign anything was missing,
                    // so "read the whole file" beliefs were silently wrong.
                    val output = if (content.length > MAX_OUTPUT_CHARS) {
                        content.take(MAX_OUTPUT_CHARS) +
                            "\n…(truncated at $MAX_OUTPUT_CHARS chars — file_read caps single reads; use shell/python to page through the rest, or ask for specific sections)"
                    } else content
                    ToolResult(
                        ok = true,
                        output = output,  // hard cap to keep prompt small, now WITH an honest marker
                        durationMs = System.currentTimeMillis() - t0,
                        citation = Citation("file", file.uri.toString(), "file: $path"),
                    )
                } ?: ToolResult(ok = false, output = "", error = "Could not open stream", durationMs = System.currentTimeMillis() - t0)
            } catch (e: Exception) {
                ToolResult(ok = false, output = "", error = "Read failed: ${e.message}", durationMs = System.currentTimeMillis() - t0)
            }
        }
    }

    private companion object {
        const val MAX_OUTPUT_CHARS = 50_000
        const val MAX_READ_BYTES = 200_000L
    }

    private fun navigate(root: DocumentFile, path: String): DocumentFile? {
        var current = root
        for (segment in path.trim('/').split('/').filter { it.isNotBlank() }) {
            current = current.findFile(segment) ?: return null
        }
        return current
    }
}

/**
 * Content chars one on-device reply can carry with room to spare: 2048 output
 * tokens at a conservative ~4 chars/token, minus the call's JSON envelope,
 * escaping (every newline becomes \n) and template overhead. Larger content
 * must be written in append=true pieces.
 */
internal const val RECOMMENDED_WRITE_CHUNK_CHARS = 4_000

/** ContentResolver stream mode: append past the end ("wa") or truncate ("wt"). */
internal fun fileWriteStreamMode(append: Boolean): String = if (append) "wa" else "wt"

/**
 * file_write — write/create/overwrite a file in the workspace.
 */
class FileWriteTool(private val appContext: Context) : Tool {
    override val name = "file_write"
    override val description = "Write text content to a file in the workspace. " +
        "Overwrites if exists, creates if not. Use for saving artifacts, reports, generated code. " +
        "Long content: this engine can only emit about $RECOMMENDED_WRITE_CHUNK_CHARS chars per " +
        "reply, so write bigger files in pieces — first call with append=false, then keep " +
        "calling with append=true; each call appends to the end of the same file."

    override fun schema() = JsonObject().apply {
        addProperty("type", "object")
        add("properties", JsonObject().apply {
            add("path", JsonObject().apply {
                addProperty("type", "string")
                addProperty("description", "Relative path inside workspace, e.g. 'report.csv'")
            })
            add("content", JsonObject().apply {
                addProperty("type", "string")
                addProperty("description", "Text content to write (this chunk only, when appending).")
            })
            add("append", JsonObject().apply {
                addProperty("type", "boolean")
                addProperty("description", "Append to the end of an existing file instead of " +
                    "overwriting it. Default false. Use for content too long for one reply: " +
                    "first call append=false, then append=true until the file is complete.")
            })
        })
        add("required", com.google.gson.JsonArray().apply { add("path"); add("content") })
    }

    override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult = withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        workspaceCall(t0) {
            if (ctx.workspaceUri.isNullOrBlank()) {
                return@withContext ToolResult(ok = false, output = "", error = "No workspace granted.", durationMs = System.currentTimeMillis() - t0)
            }
            // A-18: an explicit JSON null must not become a thrown
            // UnsupportedOperationException out of run().
            val path = input.get("path")?.takeIf { !it.isJsonNull }?.asString
                ?: return@withContext ToolResult(ok = false, output = "", error = "missing path", durationMs = System.currentTimeMillis() - t0)
            val content = input.get("content")?.takeIf { !it.isJsonNull }?.asString
                ?: return@withContext ToolResult(ok = false, output = "", error = "missing content", durationMs = System.currentTimeMillis() - t0)
            // Models occasionally send booleans as strings ("true"); schema
            // validation upstream enforces the type, so this is a safe fallback.
            val append = input.get("append")?.takeIf { it.isJsonPrimitive }?.let { p ->
                val prim = p.asJsonPrimitive
                when {
                    prim.isBoolean -> prim.asBoolean
                    prim.isString -> prim.asString.equals("true", ignoreCase = true)
                    else -> false
                }
            } ?: false
            if (content.length > MAX_WRITE_CHARS) {
                return@withContext ToolResult(ok = false, output = "",
                    error = "Content too large (${content.length} chars, cap $MAX_WRITE_CHARS). " +
                        "Write it in pieces with append=true, or use shell/python with the workspace.",
                    durationMs = System.currentTimeMillis() - t0)
            }
            val root = DocumentFile.fromTreeUri(appContext, Uri.parse(ctx.workspaceUri))
                ?: return@withContext ToolResult(ok = false, output = "", error = "Invalid workspace URI", durationMs = System.currentTimeMillis() - t0)

            // Walk path, creating directories as needed
            val segments = path.trim('/').split('/').filter { it.isNotBlank() }
            var current = root
            for ((i, segment) in segments.withIndex()) {
                if (i == segments.lastIndex) {
                    // File
                    val existing = current.findFile(segment)
                    if (existing != null && existing.isDirectory) {
                        // Audit L-6: a name collision with a DIRECTORY is an honest
                        // error, not a provider-suffixed duplicate file.
                        return@withContext ToolResult(ok = false, output = "",
                            error = "'$path' exists as a DIRECTORY — pick a different file name.",
                            durationMs = System.currentTimeMillis() - t0)
                    }
                    val target = existing?.takeIf { it.isFile }
                        ?: run {
                            // A-15: findFile() hides a provider failure, so a
                            // null here can mean the grant is gone, not that
                            // the name is free. Probe before creating.
                            requireWorkspaceReachable(appContext, current)
                            current.createFile("text/plain", segment)
                        }
                        ?: return@withContext ToolResult(ok = false, output = "", error = "Could not create file: $segment", durationMs = System.currentTimeMillis() - t0)
                    // "wa" appends (a new file created just above starts empty),
                    // "wt" truncates. Appending is how a payload bigger than the
                    // engine's output ceiling is written without truncation.
                    val mode = fileWriteStreamMode(append)
                    try {
                        appContext.contentResolver.openOutputStream(target.uri, mode)?.use { os ->
                            os.write(content.toByteArray())
                        } ?: return@withContext ToolResult(ok = false, output = "", error = "Could not open output stream", durationMs = System.currentTimeMillis() - t0)
                    } catch (e: Exception) {
                        return@withContext ToolResult(ok = false, output = "", error = "Write failed: ${e.message}", durationMs = System.currentTimeMillis() - t0)
                    }
                    // M9 (code review, 2026-11): SAF providers may rename a file
                    // on create (adding an extension, uniquifying a collision).
                    // The tool reports the file's REAL name — a reported path
                    // that does not exist is a lie the model trips over on the
                    // next file_read.
                    val (actualPath, renameNote) = resolveWrittenPath(path, target.name ?: segment)
                    val verb = if (append) "Appended" else "Wrote"
                    val total = target.length()
                    return@withContext ToolResult(
                        ok = true,
                        output = "$verb ${content.length} chars to $actualPath" +
                            (if (append) " (file is now $total bytes)" else "") + renameNote,
                        durationMs = System.currentTimeMillis() - t0,
                        citation = Citation("file", target.uri.toString(), "file: $actualPath"),
                    )
                } else {
                    // Directory
                    val dir = current.findFile(segment)?.takeIf { it.isDirectory }
                        ?: current.createDirectory(segment)
                    if (dir == null) {
                        // A-15: distinguish "the provider refused this name"
                        // from "the workspace grant is gone".
                        requireWorkspaceReachable(appContext, current)
                        return@withContext ToolResult(ok = false, output = "", error = "Could not create directory: $segment", durationMs = System.currentTimeMillis() - t0)
                    }
                    current = dir
                }
            }
            ToolResult(ok = false, output = "", error = "Empty path", durationMs = System.currentTimeMillis() - t0)
        }
    }

    private companion object {
        /** 1 MB cap on a single file_write payload. */
        const val MAX_WRITE_CHARS = 1_000_000
    }
}

/**
 * M10 (code review, 2026-11): file_list bounds. The old walker recursed
 * without limit in depth or entries — a deep or huge tree produced
 * megabytes of listing. Bounded, with an honest truncation note appended
 * by the caller.
 */
internal const val MAX_LIST_DEPTH = 12
internal const val MAX_LIST_ENTRIES = 2000

/** M10: walker state — depth, entry count, and which cap fired. */
internal class ListBudget {
    var depth = 0
    var entries = 0
    var truncatedByEntries = false
    var truncatedByDepth = false
}

/**
 * #88: the note that tells the model the listing is partial. The old `when`
 * had no combined branch, so when both caps fired only the entry note was
 * printed and the model was never told the depth cut it too.
 */
internal fun listTruncationNote(budget: ListBudget): String? = when {
    budget.truncatedByEntries && budget.truncatedByDepth ->
        "…(listing truncated: both the $MAX_LIST_ENTRIES-entry cap and the " +
            "$MAX_LIST_DEPTH-level depth cap were reached — list subfolders individually " +
            "and ask for deeper folders separately)"
    budget.truncatedByEntries ->
        "…(listing truncated: $MAX_LIST_ENTRIES-entry cap reached — list subfolders individually for more)"
    budget.truncatedByDepth ->
        "…(listing truncated: $MAX_LIST_DEPTH-level depth cap reached — list deeper subfolders individually)"
    else -> null
}

/** M10: bounded recursive listing. Pure over DocumentFile, unit-testable. */
internal fun listBounded(df: DocumentFile, prefix: String, out: StringBuilder, budget: ListBudget) {
    if (budget.depth >= MAX_LIST_DEPTH) {
        // A-17: an EMPTY folder at the depth limit is not a truncation. The
        // old guard set the flag before even looking, so a complete listing
        // of a shallow tree with one empty deep folder was reported as cut.
        if (df.listFiles().isNotEmpty()) budget.truncatedByDepth = true
        return
    }
    val children = df.listFiles()
    for (child in children) {
        if (budget.entries >= MAX_LIST_ENTRIES) {
            budget.truncatedByEntries = true
            return
        }
        val rel = if (prefix.isBlank()) child.name ?: "?" else "$prefix/${child.name}"
        budget.entries++
        if (child.isDirectory) {
            out.appendLine("[dir] $rel/")
            budget.depth++
            listBounded(child, rel, out, budget)
            budget.depth--
            if (budget.entries >= MAX_LIST_ENTRIES) {
                budget.truncatedByEntries = true
                return
            }
        } else {
            val kb = child.length() / 1024
            out.appendLine("      $rel (${kb}KB)")
        }
    }
}

/**
 * M9 (code review, 2026-11): the path file_write REPORTS. SAF providers
 * may rename a created file (extension added, collision uniquified), so
 * the reported path must be built from the file's REAL name — plus an
 * explicit note when it differs from what was requested. Returns
 * (actualPath, note); the note is "" when nothing was renamed.
 */
internal fun resolveWrittenPath(requested: String, actualName: String): Pair<String, String> {
    val req = requested.trim('/')
    val requestedName = req.substringAfterLast('/')
    val dirPart = if (req.contains('/')) req.substringBeforeLast('/') else ""
    val actualPath = if (dirPart.isBlank()) actualName else "$dirPart/$actualName"
    val note = if (actualName != requestedName) {
        " — NOTE: the storage provider renamed '$requestedName' to '$actualName'"
    } else ""
    return actualPath to note
}
