package host.vorv.computer

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * The app's own computer, on disk.
 *
 * One private tree that the agent treats as its machine: a home directory,
 * a place to put projects, a scratch area, a bin for its own tooling and a
 * log of everything it ran. Nothing here is shared, user-visible storage, so
 * no other app and no SAF provider can swap a file out from under a running
 * task, and no path is ever handed to a shell.
 *
 * Deliberately plain `java.io.File`: no Android types, so the whole thing is
 * exercised by JVM unit tests with a temp directory.
 */
class ComputerHome(
    val root: File,
    /** Injectable clock so the usage window is testable. */
    private val now: () -> Long = System::currentTimeMillis,
) {

    val homeDir: File get() = dir("home")
    val projectsDir: File get() = dir("projects")
    val scratchDir: File get() = dir("tmp")
    val binDir: File get() = dir("bin")
    val logDir: File get() = dir("log")

    val auditFile: File get() = File(logDir, "audit.log")

    private val usageLock = Any()
    private var usageAt = Long.MIN_VALUE
    private var usageBytes = 0L

    /** Bytes promised to runs that have passed the check but not finished. */
    private var reservedBytes = 0L

    /**
     * Bytes currently used under [root], counted without following links out.
     *
     * The walk costs one stat per file and [Computer.run] asks before every
     * run, while the tree can hold 512 MB of projects, so the answer is reused
     * for [USAGE_TTL_MS] instead of walking the whole tree for every tool call
     * (#10). The price is stated plainly: a write that lands inside the window
     * is counted from the next reading, so one burst can overrun the quota by
     * what it wrote in those seconds.
     */
    fun usedBytes(): Long = synchronized(usageLock) {
        val at = now()
        val stale = usageAt == Long.MIN_VALUE || at < usageAt || at - usageAt >= USAGE_TTL_MS
        if (stale) {
            usageBytes = if (!root.isDirectory) 0L else measure(root)
            usageAt = at
        }
        usageBytes
    }

    /**
     * Sums regular files only. The old walk used `isFile` + `length()`, which
     * follows a symlink and counted a file outside the tree as if it lived
     * here; `walkFileTree` without FOLLOW_LINKS does not descend a link and
     * reports a link as a link, not a regular file (code review finding 12).
     */
    private fun measure(start: File): Long {
        var total = 0L
        try {
            Files.walkFileTree(
                start.toPath(),
                object : SimpleFileVisitor<Path>() {
                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (attrs.isRegularFile) total += attrs.size()
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult =
                        FileVisitResult.CONTINUE
                },
            )
        } catch (_: IOException) {
            // An unreadable subtree is not counted; the next reading retries.
        }
        return total
    }

    /**
     * Promises [bytes] to one run before it starts. Two runs that start
     * together used to both pass the check and then both write, because the
     * check and the write were not one decision (code review finding 13).
     * Callers must [release] in a finally, including when provision fails.
     */
    fun reserve(bytes: Long, quotaBytes: Long = DEFAULT_QUOTA): Boolean = synchronized(usageLock) {
        if (usedBytes() + reservedBytes + bytes > quotaBytes) {
            false
        } else {
            reservedBytes += bytes
            true
        }
    }

    /** Returns a reservation made by [reserve]. */
    fun release(bytes: Long) {
        synchronized(usageLock) {
            reservedBytes = (reservedBytes - bytes).coerceAtLeast(0L)
        }
    }

    /**
     * Refuses work that would push the workspace past [quotaBytes]. Quotas are
     * checked before a task starts, never by killing it halfway: a task that
     * dies mid-write is how you get a corrupt tree.
     */
    fun hasRoomFor(bytes: Long, quotaBytes: Long = DEFAULT_QUOTA): Boolean =
        usedBytes() + bytes <= quotaBytes

    /** Creates the standard tree. Returns a list of what could not be created. */
    fun provision(): List<String> =
        listOf(homeDir, projectsDir, scratchDir, binDir, logDir)
            .filterNot { it.isDirectory || it.mkdirs() }
            .map { "cannot create $it" }

    /**
     * A fresh, empty scratch directory for one task, created on the spot.
     *
     * The old version only computed a name — it never created or cleared the
     * directory — and two different ids that sanitise to the same string
     * ("a b" and "ab") shared one folder. The suffix comes from the raw id,
     * so it is stable for one task and different for those two (finding 14).
     * Callers own cleanup after this.
     */
    fun scratchFor(taskId: String): File {
        val safe = taskId.filter { it.isLetterOrDigit() || it == '-' || it == '_' }.take(64)
            .ifEmpty { "task" }
        val suffix = if (safe == taskId) "" else "-" + Integer.toHexString(taskId.hashCode())
        val dir = File(scratchDir, safe + suffix)
        dir.deleteRecursively()
        dir.mkdirs()
        return dir
    }

    private fun dir(name: String): File = File(root, name)

    companion object {
        /** 512 MB. Big enough for real projects, small enough to notice. */
        const val DEFAULT_QUOTA: Long = 512L * 1024 * 1024

        /** How long one usage reading is reused before the tree is walked again. */
        const val USAGE_TTL_MS: Long = 5_000
    }
}
