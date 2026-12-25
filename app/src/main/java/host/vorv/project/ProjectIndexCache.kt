package host.vorv.project

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Keeps one index per open project folder and refreshes it off the main thread.
 *
 * Why a cache and not a build per message: a first index of a ten-thousand-file
 * tree takes seconds, and doing that inside a prompt build would look like the
 * app had hung. Why [MAX_AGE_MS] rather than watching files: SAF has no cheap
 * change notification, so the index is rebuilt after a quiet interval instead,
 * and the rebuild is incremental — unchanged files are reused by fingerprint.
 *
 * Every failure is a stated [Snapshot] with its reason. Null means "do not know
 * yet, and the caller must say so", never "no project" — and never another
 * folder's index.
 */
object ProjectIndexCache {

    private const val MAX_AGE_MS = 10 * 60 * 1000L

    private val mutex = Mutex()
    private var uri: String? = null
    private var snapshot: IndexSnapshot? = null
    private var builtAt = 0L
    private var failure: String? = null
    private var failedAt = 0L

    /** The current index for [treeUri], building or refreshing it if needed. */
    suspend fun get(context: Context, treeUri: String, force: Boolean = false): Result =
        cached(treeUri, force) { DocTreeFileSource(context, Uri.parse(treeUri)) }

    /**
     * The cache body. [open] builds the source for [treeUri] and is not called
     * when a fresh index is already held, so the public entry point does not
     * touch SAF on a cache hit.
     */
    internal suspend fun cached(
        treeUri: String,
        force: Boolean = false,
        retryAfterMs: Long = MAX_AGE_MS,
        open: () -> FileSource,
    ): Result {
        if (treeUri.isBlank()) return Result(null, "No project folder is open.")
        mutex.withLock {
            val now = System.currentTimeMillis()
            if (!force && uri == treeUri) {
                // A-66: a failure used to be returned forever. It is cached for
                // a bounded retry window only; afterwards the folder is tried
                // again, so one transient provider error does not disable
                // project context for the rest of the process.
                if (failure != null && now - failedAt < retryAfterMs) {
                    return Result(snapshot, failure)
                }
                val fresh = snapshot != null && now - builtAt < MAX_AGE_MS
                if (fresh) return Result(snapshot, null)
            }
            return withContext(Dispatchers.IO) {
                // Only this folder's own index may be reused. The old code read
                // this after the failure branch had already pointed the cache at
                // the new folder, so a folder that could not be opened was
                // answered with the previous folder's code.
                val previous = if (uri == treeUri) snapshot else null
                fun failed(problem: String): Result {
                    // The cache now describes the folder that was asked for, and
                    // nothing else: its own previous index if it had one, or
                    // null. A failure for one folder must not be reported
                    // against another.
                    uri = treeUri
                    snapshot = previous
                    builtAt = 0L
                    failure = problem
                    failedAt = now
                    return Result(previous, problem)
                }
                val source = open()
                source.problem?.let { return@withContext failed(it) }
                val next = try {
                    ProjectIndexer(source).build(previous).copy(root = treeUri)
                } catch (e: Exception) {
                    return@withContext failed("Indexing the project failed: ${e.message ?: e::class.java.simpleName}")
                }
                uri = treeUri
                snapshot = next
                builtAt = System.currentTimeMillis()
                failure = null
                failedAt = 0L
                Result(next, null)
            }
        }
    }

    /** The prompt section, or a plain statement of why there is none. */
    suspend fun section(
        context: Context,
        treeUri: String,
        task: String,
        budgetTokens: Int = 1_200,
        computer: ComputerFiles.Summary? = ComputerFiles.forApp(context.filesDir).summary(),
    ): String {
        val result = get(context, treeUri)
        val body = ProjectContext.build(
            result.snapshot,
            task,
            budgetTokens,
            computer = computer,
        )
        val problem = result.problem ?: return body
        return "$body\n\nIndex status: $problem"
    }

    data class Result(val snapshot: IndexSnapshot?, val problem: String?)
}
