package host.vorv.tools

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import com.google.gson.JsonObject
import host.vorv.agent.ConsentDecision
import host.vorv.agent.ConsentPlan
import host.vorv.project.ComputerFiles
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
 * The `place` field shared by the three file tools: which of the two places
 * the call is about. One field, one label in every answer, so the owner always
 * knows which side he is looking at.
 */
private fun placeProperty(): JsonObject = JsonObject().apply {
    addProperty("type", "string")
    addProperty(
        "description",
        "Where to work: \"phone\" (the folder picked in the Files tab) or " +
            "\"computer\" (Vorv's own Linux system, paths like /root or /etc). " +
            "Defaults to phone.",
    )
    add("enum", com.google.gson.JsonArray().apply { add(PLACE_PHONE); add(PLACE_COMPUTER) })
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
                addProperty("description", "Subdirectory to list, or empty for root. e.g. '' or 'src/'. For place=computer this is an absolute path like /root or /etc.")
            })
            add("place", placeProperty())
        })
        add("required", com.google.gson.JsonArray().apply { add("path") })
    }

    override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult = withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        // docs/RULES.md: the reader reaches TWO places — the phone folder and
        // Vorv's own computer — and the answer always says which one it read.
        if (computerPlace(input)) return@withContext computerListResult(appContext, input, t0)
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
                addProperty("description", "Relative path inside workspace, e.g. 'src/index.ts'. For place=computer this is an absolute path like /root/notes.md.")
            })
            add("place", placeProperty())
        })
        add("required", com.google.gson.JsonArray().apply { add("path") })
    }

    override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult = withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        if (computerPlace(input)) return@withContext computerReadResult(appContext, input, t0)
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
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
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

/** 84: the staging name a write is assembled under before it is swapped in. */
internal const val ATOMIC_STAGING_SUFFIX = ".vorv-new"

/** 84: where the previous document waits while the swap runs. */
internal const val ATOMIC_BACKUP_SUFFIX = ".vorv-old"

/** Outcome of [stageDocumentWrite]: the document holding the new content, or why not. */
internal data class DocumentWrite(val document: DocumentFile?, val error: String? = null)

/**
 * 84: a SAF provider may append an extension to a renamed document, so the
 * backup is found by name prefix, not only by the exact name asked for.
 */
private fun findSuffixed(dir: DocumentFile, name: String, suffix: String): DocumentFile? {
    val exact = dir.findFile(name + suffix)?.takeIf { it.isFile }
    if (exact != null) return exact
    return dir.listFiles().firstOrNull {
        it.isFile && it.name?.startsWith(name + suffix) == true
    }
}

/**
 * 84 (code review, 2026-11): replace [name] in [dir] without ever truncating
 * the existing document in place.
 *
 * SAF has no rename-over-existing primitive, which is why the old code wrote
 * straight into the target and a crash mid-write left the user's document
 * cut off with no backup. The two renames below are the closest the platform
 * offers: the full content is written and closed under a staging name while
 * the real document is untouched, then the old document is moved aside and
 * the staging one moved into its place. A kill at any point leaves either the
 * old document, or its complete previous bytes under the backup name — never
 * a half-written document under the real name. A leftover backup from an
 * interrupted swap is repaired on the next write. A provider that cannot
 * rename is refused: the code never falls back to an in-place write, because
 * that is the same truncation risk under a different trigger.
 *
 * [write] must write the complete content to the document it is given.
 * Returns the final document, whose [DocumentFile.getName] may differ from
 * [name] if the provider renamed it.
 */
internal fun stageDocumentWrite(
    dir: DocumentFile,
    name: String,
    mime: String,
    write: (DocumentFile) -> Unit,
): DocumentWrite {
    // A crash between the two renames leaves the previous content under the
    // backup name. Put it back before anything else, so the next write starts
    // from a real document rather than from a half-finished swap.
    var existing = dir.findFile(name)?.takeIf { it.isFile }
    if (existing == null) {
        val orphan = findSuffixed(dir, name, ATOMIC_BACKUP_SUFFIX)
        if (orphan != null && orphan.renameTo(name)) existing = orphan
    }

    val staging = dir.createFile(mime, name + ATOMIC_STAGING_SUFFIX)
        ?: return DocumentWrite(null, "could not create a staging document beside '$name'")
    // The whole content is written and closed HERE, while the real document is
    // still untouched: a failure or kill during this step loses only the
    // staging copy.
    try {
        write(staging)
    } catch (e: Exception) {
        staging.delete()
        return DocumentWrite(null, "the write failed before '$name' was touched: ${e.message}")
    }

    if (existing == null) {
        if (!staging.renameTo(name)) {
            staging.delete()
            return DocumentWrite(null, "could not give the new document the name '$name'")
        }
        return DocumentWrite(staging)
    }

    // Smallest window the platform allows: move the old document aside, move
    // the complete new one into its place, then drop the old.
    findSuffixed(dir, name, ATOMIC_BACKUP_SUFFIX)?.delete()
    if (!existing.renameTo(name + ATOMIC_BACKUP_SUFFIX)) {
        // A provider that cannot rename has no atomic swap. Writing in place
        // would reopen the defect this function exists to close — a failure
        // would truncate the user's document — so refuse, original intact.
        staging.delete()
        return DocumentWrite(
            null,
            "the provider cannot rename '$name', so the overwrite was refused " +
                "— the original is unchanged",
        )
    }
    if (!staging.renameTo(name)) {
        val restored = existing.renameTo(name)
        staging.delete()
        return DocumentWrite(
            null,
            if (restored) {
                "could not replace '$name' — the original is unchanged"
            } else {
                "could not replace '$name' — the old content is kept as the backup " +
                    "and is restored on the next write"
            },
        )
    }
    // This object is the old document, renamed aside: delete it by object, not
    // by a guessed name a provider may have extended.
    existing.delete()
    return DocumentWrite(staging)
}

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
            add("place", placeProperty())
            // A write into Vorv's own computer is a change to it: the same
            // five-line plan every risky action carries.
            add(ConsentPlan.FIELD, ConsentPlan.schema())
        })
        add("required", com.google.gson.JsonArray().apply { add("path"); add("content") })
    }

    override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult = withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        if (computerPlace(input)) {
            return@withContext computerWriteResult(appContext, input, ctx, t0)
        }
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
                    // 84: an overwrite never truncates the real document in
                    // place — the content is written to a staging document
                    // first and swapped in (see [stageDocumentWrite]). Append
                    // is exempt by construction: it only ever adds to the end,
                    // so a kill leaves the old content plus a prefix of this
                    // chunk, never a truncated old file.
                    val target: DocumentFile = if (append) {
                        val file = existing?.takeIf { it.isFile }
                            ?: run {
                                // A-15: findFile() hides a provider failure, so a
                                // null here can mean the grant is gone, not that
                                // the name is free. Probe before creating.
                                requireWorkspaceReachable(appContext, current)
                                current.createFile("text/plain", segment)
                            }
                            ?: return@withContext ToolResult(ok = false, output = "", error = "Could not create file: $segment", durationMs = System.currentTimeMillis() - t0)
                        // "wa" appends (a new file created just above starts empty).
                        try {
                            appContext.contentResolver
                                .openOutputStream(file.uri, fileWriteStreamMode(true))?.use { os ->
                                    os.write(content.toByteArray())
                                } ?: return@withContext ToolResult(ok = false, output = "", error = "Could not open output stream", durationMs = System.currentTimeMillis() - t0)
                        } catch (e: Exception) {
                            return@withContext ToolResult(ok = false, output = "", error = "Write failed: ${e.message}", durationMs = System.currentTimeMillis() - t0)
                        }
                        file
                    } else {
                        if (existing == null) requireWorkspaceReachable(appContext, current)
                        val written = stageDocumentWrite(current, segment, "text/plain") { doc ->
                            appContext.contentResolver
                                .openOutputStream(doc.uri, fileWriteStreamMode(false))?.use { os ->
                                    os.write(content.toByteArray())
                                } ?: throw java.io.IOException("could not open the staging stream")
                        }
                        written.document ?: return@withContext ToolResult(
                            ok = false, output = "",
                            error = "Write failed: ${written.error}",
                            durationMs = System.currentTimeMillis() - t0,
                        )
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

/**
 * A size the model and the owner can check. The old listing divided by 1024
 * and printed "0KB" for every file under a kilobyte, so the owner's five
 * small workspace files all looked empty.
 */
internal fun fileSizeLabel(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${bytes / 1024} KB"
    bytes < 1024L * 1024 * 1024 -> "${bytes / (1024 * 1024)} MB"
    else -> "${bytes / (1024L * 1024 * 1024)} GB"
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
            out.appendLine("      $rel (${fileSizeLabel(child.length())})")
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
