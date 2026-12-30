package host.vorv.tools

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.google.gson.JsonObject
import host.vorv.agent.ConsentDecision
import host.vorv.agent.ConsentPlan
import host.vorv.project.ComputerFiles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * file_delete — remove a file or a folder.
 *
 * The owner asked for this in the field: "delete the wifi scanner" and Vorv
 * had NO tool that could delete anything, so it read the same project over and
 * over until the file_read budget ran out and the task died stuck. The tool
 * was missing; this is it.
 *
 * Two rules that make it safe:
 *
 *  1. A delete is a change to the owner's stuff, so it carries the same
 *     five plain-English lines as every other risky action (docs/RULES.md).
 *     The MODEL writes them; a call without a complete plan deletes nothing.
 *  2. A FOLDER is only deleted when the model says `recursive: true`, and the
 *     base folders themselves (the guest home, the built-app folder, the
 *     computer's root) are never deleted — only what is inside them.
 *
 * The answer says exactly what was removed: a name that no longer exists is
 * a lie the model would otherwise carry into its next sentence.
 */
class FileDeleteTool(private val appContext: Context) : Tool {
    override val name = "file_delete"
    override val description = "Delete a file or a folder. " +
        "Use file_list first to find the exact path. " +
        "Deleting a FOLDER removes everything inside it and needs recursive=true. " +
        "Deleting is permanent and asks the owner first with a plain-English plan."

    override fun schema() = JsonObject().apply {
        addProperty("type", "object")
        add("properties", JsonObject().apply {
            add("path", JsonObject().apply {
                addProperty("type", "string")
                addProperty(
                    "description",
                    "Relative path inside the granted workspace, e.g. 'wifi-scanner' or " +
                        "'wifi-scanner/src/WifiScanner.java'. For place=computer this is an " +
                        "absolute path like /root/notes.md.",
                )
            })
            add("recursive", JsonObject().apply {
                addProperty("type", "boolean")
                addProperty(
                    "description",
                    "Set true ONLY when you mean to delete a FOLDER and everything inside it. " +
                        "A folder without this is refused.",
                )
            })
            add("place", placeProperty())
            add(ConsentPlan.FIELD, ConsentPlan.schema())
        })
        // 0.9.91: the plan is REQUIRED here, exactly as it is for every other
        // risky action (shell, linux_run, self_update, build_app, schedule…).
        // A delete without a plan was refused at run time, but the SCHEMA
        // said the plan was optional — so the model was invited to send a
        // delete with no plan, and the call was wasted. The schema now says
        // what the tool actually needs.
        add("required", com.google.gson.JsonArray().apply {
            add("path")
            add(ConsentPlan.FIELD)
        })
    }

    override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult = withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        if (computerPlace(input)) {
            return@withContext computerDeleteResult(appContext, input, ctx, t0)
        }
        workspaceCall(t0) {
            if (ctx.workspaceUri.isNullOrBlank()) {
                return@withContext ToolResult(
                    ok = false, output = "",
                    error = "No workspace granted. Ask the user to open the Files tab and pick a folder.",
                    durationMs = System.currentTimeMillis() - t0,
                )
            }
            val path = input.get("path")?.takeIf { !it.isJsonNull }?.asString?.trim()
                ?: return@withContext ToolResult(
                    ok = false, output = "", error = "missing path",
                    durationMs = System.currentTimeMillis() - t0,
                )
            if (path.isEmpty()) {
                return@withContext ToolResult(
                    ok = false, output = "",
                    error = "the workspace root itself is never deleted — name the file or folder to remove",
                    durationMs = System.currentTimeMillis() - t0,
                )
            }
            val recursive = booleanArg(input, "recursive")
            val root = DocumentFile.fromTreeUri(appContext, Uri.parse(ctx.workspaceUri))
                ?: return@withContext ToolResult(
                    ok = false, output = "", error = "Invalid workspace URI",
                    durationMs = System.currentTimeMillis() - t0,
                )

            val target = navigateDocument(root, path)
            if (target == null) {
                // findFile() hides a provider failure, so a revoked grant must
                // not be reported as a missing file.
                requireWorkspaceReachable(appContext, root)
                return@withContext ToolResult(
                    ok = false, output = "", error = "File not found: $path",
                    durationMs = System.currentTimeMillis() - t0,
                )
            }
            return@withContext deleteFromDocument(
                path = path,
                recursive = recursive,
                target = target,
                consentPlan = ConsentPlan.parse(input.get(ConsentPlan.FIELD)),
                ctx = ctx,
                t0 = t0,
            )
        }
    }
}

/** Walks a slash-separated path down a document tree. */
internal fun navigateDocument(root: DocumentFile, path: String): DocumentFile? {
    var current = root
    for (segment in path.trim('/').split('/').filter { it.isNotBlank() }) {
        current = current.findFile(segment) ?: return null
    }
    return current
}

/**
 * The delete itself, split out from the SAF plumbing so it can be exercised
 * against a real document tree.
 *
 * The order matters and is the point of this function:
 *  1. a FOLDER without `recursive` is refused and nothing is touched;
 *  2. without the five plain lines nothing is touched;
 *  3. only after the owner ALLOWS is anything removed;
 *  4. what was removed is reported truthfully.
 */
internal suspend fun deleteFromDocument(
    path: String,
    recursive: Boolean,
    target: DocumentFile?,
    consentPlan: ConsentPlan?,
    ctx: ToolContext,
    t0: Long,
): ToolResult {
    if (target == null) {
        return ToolResult(
            ok = false, output = "", error = "File not found: $path",
            durationMs = System.currentTimeMillis() - t0,
        )
    }
    if (target.isDirectory && !recursive) {
        return ToolResult(
            ok = false, output = "",
            error = "'$path' is a folder. Deleting it removes everything inside it, so it " +
                "needs recursive=true. List it first to see what it holds.",
            durationMs = System.currentTimeMillis() - t0,
        )
    }

    // docs/RULES.md: anything that changes the owner's stuff comes with
    // a plan in plain words, and he accepts or denies it.
    val plan = consentPlan
        ?: return ToolResult(
            ok = false, output = "",
            error = noPlanText("the deletion of '$path'"),
            durationMs = System.currentTimeMillis() - t0,
        )
    val decision = try {
        ctx.askConsent(plan, "file", "file: $path")
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        ConsentDecision.FAILED(e.message ?: e.javaClass.simpleName)
    }
    when (decision) {
        ConsentDecision.ALLOWED -> Unit
        ConsentDecision.DENIED -> return ToolResult(
            ok = false, output = "", error = "User DENIED the deletion. Nothing was deleted.",
            durationMs = System.currentTimeMillis() - t0,
        )
        ConsentDecision.NO_ANSWER -> return ToolResult(
            ok = false, output = "", error = noAnswerText("the deletion of '$path'"),
            durationMs = System.currentTimeMillis() - t0,
        )
        ConsentDecision.UNEXPLAINED -> return ToolResult(
            ok = false, output = "", error = noPlanText("the deletion of '$path'"),
            durationMs = System.currentTimeMillis() - t0,
        )
        is ConsentDecision.FAILED -> return ToolResult(
            ok = false, output = "",
            error = consentFailureText(decision.reason, "the deletion of '$path'"),
            durationMs = System.currentTimeMillis() - t0,
        )
    }

    val removed = deleteTree(target, recursive)
    if (!removed.ok) {
        return ToolResult(
            ok = false, output = "",
            error = "The delete failed: ${removed.error}. Nothing is claimed as deleted.",
            durationMs = System.currentTimeMillis() - t0,
        )
    }
    return ToolResult(
        ok = true,
        output = "Deleted $path from the workspace" +
            if (removed.files > 0 || removed.dirs > 0) {
                " (${removed.files} file(s), ${removed.dirs} folder(s))"
            } else {
                ""
            } + ".",
        durationMs = System.currentTimeMillis() - t0,
        citation = Citation("file", ctx.workspaceUri ?: path, "file: $path (deleted)"),
    )
}

/** A boolean argument that tolerates the string "true" some models send. */
internal fun booleanArg(input: JsonObject, key: String): Boolean =
    input.get(key)?.takeIf { it.isJsonPrimitive }?.let { p ->
        val prim = p.asJsonPrimitive
        when {
            prim.isBoolean -> prim.asBoolean
            prim.isString -> prim.asString.trim().equals("true", ignoreCase = true)
            else -> false
        }
    } ?: false

/** What a recursive delete really removed. */
internal data class RemovedCounts(val files: Int, val dirs: Int, val ok: Boolean, val error: String? = null)

/**
 * The bounds one recursive delete works within.
 *
 * 0.9.91: the walk had no bounds at all, so a folder with a very deep tree
 * (or a very large one) kept the tool running until the kernel's own wall
 * ended it — and the owner was then told the delete "timed out", not what
 * had really happened. The walk now stops at a stated depth and a stated
 * number of entries, and says so.
 */
internal class DeleteBudget(
    val maxDepth: Int = 64,
    val maxEntries: Int = 20_000,
) {
    var entries: Int = 0
        private set

    /** True when one more entry may be removed. */
    fun take(): Boolean {
        entries++
        return entries <= maxEntries
    }

    /** The sentence for a breach, or null when nothing was broken. */
    fun breachReason(depth: Int): String? = when {
        depth > maxDepth ->
            "the folder is nested deeper than $maxDepth levels, so the delete stopped there — " +
                "delete the inner folders first"
        entries > maxEntries ->
            "the folder holds more than $maxEntries entries, so the delete stopped there — " +
                "delete it in smaller pieces"
        else -> null
    }
}

/**
 * Remove a SAF document, and its children when it is a folder.
 *
 * Children are removed BEFORE their parent: a provider refuses to delete a
 * non-empty folder, and a half-deleted tree must not be reported as deleted.
 * The counts are what was really removed, and `ok` is false when anything
 * was left behind.
 */
internal fun deleteTree(target: DocumentFile, recursive: Boolean): RemovedCounts =
    deleteTree(target, recursive, depth = 0, budget = DeleteBudget())

internal fun deleteTree(
    target: DocumentFile,
    recursive: Boolean,
    depth: Int,
    budget: DeleteBudget,
): RemovedCounts {
    var files = 0
    var dirs = 0
    if (depth > budget.maxDepth) {
        return RemovedCounts(files, dirs, false, budget.breachReason(depth))
    }
    if (!budget.take()) {
        return RemovedCounts(files, dirs, false, budget.breachReason(depth))
    }
    if (target.isDirectory && recursive) {
        val children = target.listFiles()
        for (child in children) {
            val childCounts = deleteTree(child, recursive, depth + 1, budget)
            if (!childCounts.ok) {
                return RemovedCounts(files, dirs, false, childCounts.error)
            }
            files += childCounts.files
            dirs += childCounts.dirs
        }
        if (!target.delete()) {
            return RemovedCounts(files, dirs, false, "the folder '${docName(target)}' could not be removed")
        }
        dirs++
    } else {
        if (!target.delete()) {
            return RemovedCounts(files, dirs, false, "'${docName(target)}' could not be removed")
        }
        files++
    }
    return RemovedCounts(files, dirs, true)
}

private fun docName(doc: DocumentFile): String = doc.name ?: "(unnamed)"
