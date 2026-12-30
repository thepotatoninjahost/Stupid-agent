package host.vorv.project

import java.io.File
import java.io.FileInputStream

/** One entry in Vorv's own computer, by its path inside that computer. */
data class ComputerEntry(val path: String, val isDir: Boolean, val sizeBytes: Long)

/**
 * The Linux file system inside Vorv, read as plain files.
 *
 * The system really is a folder in Vorv's private storage
 * (`filesDir/linux/rootfs`), so reading it needs no running process, no proot
 * and no Android permission. Writing it is a change to Vorv's own computer and
 * stays behind the consent plan.
 *
 * The guest's `/root` is NOT the image's `rootfs/root` folder: proot binds the
 * guest's home to `filesDir/linux/home` (see [host.vorv.linux.LinuxSystem]).
 * A file a program writes to `~` therefore lands in that folder, so `/root`
 * is read from there. Without this, a compiled program's output would be
 * invisible to the reader.
 *
 * Built app projects live in `filesDir/computer/projects`
 * ([host.vorv.computer.ComputerHome.projectsDir]) and are exposed as
 * `/projects`, so the project reader sees the apps Vorv really built.
 *
 * Two places only: this computer and the phone folder the owner picked. A path
 * that leaves the computer's root — by `..` or by a symlink — is refused, never
 * resolved.
 */
class ComputerFiles(
    private val rootfs: File,
    private val homeDir: File = File(rootfs.parentFile ?: rootfs, "home"),
    private val projectsDir: File? = null,
) {

    companion object {
        /** The owner's home inside the computer. */
        const val HOME = "/root"
        /** The computer's root. */
        const val ROOT = "/"
        /** Built app projects on Vorv's own computer. */
        const val PROJECTS = "/projects"
        const val MAX_ENTRIES = 300
        const val MAX_READ_BYTES = 200_000
        /** How many paths travel into the prompt. */
        private const val SUMMARY_PATHS = 40

        /** The plain line shown when the computer holds no files yet. */
        const val NOT_READY =
            "Vorv's own computer is not set up yet, so there is nothing to read there. " +
                "The phone folder still works."

        /** The app's own computer, at the paths this build really uses. */
        fun forApp(filesDir: File): ComputerFiles {
            val linux = File(filesDir, "linux")
            return ComputerFiles(
                File(linux, "rootfs"),
                File(linux, "home"),
                File(filesDir, "computer/projects"),
            )
        }
    }

    /** True when the computer's file system or built-app projects exist on disk. */
    val ready: Boolean get() = rootfs.isDirectory || projectsDir?.isDirectory == true

    /** One plain line when the computer cannot be read, or null when it can. */
    fun note(): String? = if (ready) null else NOT_READY

    /** The label that says which side is being read, with the real path. */
    fun label(path: String): String = "Vorv's computer · ${guestPath(path)}"

    /**
     * The file for [path], or null when the path leaves the computer.
     * `canonicalFile` resolves `..` and symlinks, so the prefix check is made
     * on the file that would really be opened.
     */
    fun resolve(path: String): File? = resolveWithBase(path)?.first

    /**
     * The file for [path] together with the base folder it lives in.
     *
     * The base is the folder the path was checked against: the guest home for
     * `/root...`, the built-app folder for `/projects...`, the root file
     * system for everything else. Deleting needs it: a recursive delete must
     * never walk out of the base it was allowed into.
     */
    private fun resolveWithBase(path: String): Pair<File, File>? {
        val asked = path.trim()
        if (asked.contains('\u0000')) return null
        val relative = asked.trimStart('/')
        if (relative == "projects" || relative.startsWith("projects/")) {
            val projects = projectsDir ?: return null
            val base = try {
                projects.canonicalFile
            } catch (e: Exception) {
                return null
            }
            if (!base.isDirectory) return null
            val rest = relative.removePrefix("projects").trimStart('/')
            val candidate = try {
                (if (rest.isEmpty()) base else File(base, rest)).canonicalFile
            } catch (e: Exception) {
                return null
            }
            return if (inside(base, candidate)) candidate to base else null
        }
        val base = try {
            rootfs.canonicalFile
        } catch (e: Exception) {
            return null
        }
        if (!base.isDirectory) return null
        // The guest's home is a bind of filesDir/linux/home over /root, so the
        // image's own root folder is not where a program's files land.
        if (relative == "root" || relative.startsWith("root/")) {
            val home = try {
                homeDir.canonicalFile
            } catch (e: Exception) {
                return null
            }
            val rest = relative.removePrefix("root").trimStart('/')
            val candidate = try {
                (if (rest.isEmpty()) home else File(home, rest)).canonicalFile
            } catch (e: Exception) {
                return null
            }
            return if (inside(home, candidate)) candidate to home else null
        }
        val candidate = try {
            (if (relative.isEmpty()) base else File(base, relative)).canonicalFile
        } catch (e: Exception) {
            return null
        }
        return if (inside(base, candidate)) candidate to base else null
    }

    fun list(path: String = HOME): List<ComputerEntry> {
        if (!ready) return emptyList()
        // A listing inside the guest home or built-app projects is labelled
        // by its guest path; the rest of the system keeps its own paths.
        val rootBase = try {
            rootfs.takeIf { it.isDirectory }?.canonicalFile
        } catch (e: Exception) {
            null
        }
        val homeBase = try {
            homeDir.canonicalFile
        } catch (e: Exception) {
            null
        }
        val projectsBase = try {
            projectsDir?.takeIf { it.isDirectory }?.canonicalFile
        } catch (e: Exception) {
            null
        }
        if (path.trim().trimStart('/').isEmpty() && rootBase == null) {
            return if (projectsBase != null) {
                listOf(ComputerEntry(PROJECTS, isDir = true, sizeBytes = 0L))
            } else emptyList()
        }
        val dir = resolve(path) ?: return emptyList()
        if (!dir.isDirectory) return emptyList()
        val inProjects = projectsBase != null && inside(projectsBase, dir)
        val inHome = !inProjects && homeBase != null && inside(homeBase, dir)
        val base = when {
            inProjects -> projectsBase!!
            inHome -> homeBase!!
            else -> rootBase ?: return emptyList()
        }
        val prefix = when {
            inProjects -> PROJECTS
            inHome -> HOME
            else -> ROOT
        }
        val children = dir.listFiles()?.toList().orEmpty()
        val entries = children
            .mapNotNull { child ->
                val canonical = try {
                    child.canonicalFile
                } catch (e: Exception) {
                    return@mapNotNull null
                }
                if (!inside(base, canonical)) return@mapNotNull null
                val relative = canonical.relativeTo(base).path.replace(File.separatorChar, '/')
                val guest = when {
                    relative.isEmpty() -> prefix
                    prefix == ROOT -> "/$relative"
                    else -> "$prefix/$relative"
                }
                ComputerEntry(
                    path = guest,
                    isDir = canonical.isDirectory,
                    sizeBytes = if (canonical.isFile) canonical.length() else 0L,
                )
            }
            .toMutableList()
        if (!inProjects && !inHome && rootBase != null && dir.path == rootBase.path && projectsBase != null) {
            entries += ComputerEntry(PROJECTS, isDir = true, sizeBytes = 0L)
        }
        return entries
            .distinctBy { it.path }
            .sortedWith(compareByDescending<ComputerEntry> { it.isDir }.thenBy { it.path })
            .take(MAX_ENTRIES)
    }

    /** The outcome of reading one path, so a failure is not reported as missing. */
    sealed interface ReadOutcome {
        data class Text(val text: String) : ReadOutcome
        data object NotFound : ReadOutcome
        data class Failed(val reason: String) : ReadOutcome
    }

    fun readOutcome(path: String, maxBytes: Int = MAX_READ_BYTES): ReadOutcome {
        if (!ready) return ReadOutcome.NotFound
        val file = resolve(path) ?: return ReadOutcome.NotFound
        if (!file.exists()) return ReadOutcome.NotFound
        if (file.isDirectory) return ReadOutcome.Failed("it is a folder, not a file")
        if (!file.isFile) return ReadOutcome.Failed("it is not a regular file")
        return try {
            FileInputStream(file).use { stream ->
                val buffer = java.io.ByteArrayOutputStream(minOf(maxBytes, 64 * 1024))
                val chunk = ByteArray(16 * 1024)
                while (buffer.size() < maxBytes) {
                    val wanted = minOf(chunk.size, maxBytes - buffer.size())
                    val read = stream.read(chunk, 0, wanted)
                    if (read <= 0) break
                    buffer.write(chunk, 0, read)
                }
                ReadOutcome.Text(String(buffer.toByteArray(), Charsets.UTF_8))
            }
        } catch (e: Exception) {
            ReadOutcome.Failed(e.message ?: e.javaClass.simpleName)
        }
    }

    fun read(path: String, maxBytes: Int = MAX_READ_BYTES): String? =
        (readOutcome(path, maxBytes) as? ReadOutcome.Text)?.text

    /**
     * The outcome of a delete, so a refusal is not reported as a deletion
     * and a failure is not reported as a refusal.
     */
    sealed interface DeleteOutcome {
        /** Deleted. [files] and [dirs] count what was really removed. */
        data class Deleted(val files: Int, val dirs: Int, val bytes: Long) : DeleteOutcome
        data object NotFound : DeleteOutcome
        /** The path is real but must not be deleted (a base folder, the root). */
        data class Refused(val reason: String) : DeleteOutcome
        data class Failed(val reason: String) : DeleteOutcome
    }

    /**
     * Delete [path] inside Vorv's own computer.
     *
     * The rules that make this safe, and each one has a reason:
     *  - the path is resolved with [resolveWithBase], so `..` and symlinks
     *    cannot leave the computer;
     *  - a BASE FOLDER ITSELF is never deleted — the guest home, the built-app
     *    folder and the root file system stay; only what is inside them goes;
     *  - a FOLDER is only deleted with [recursive] = true, so a mistyped path
     *    cannot empty a tree the model did not mean to empty;
     *  - the walk never leaves the base: a symlink inside the tree that points
     *    outside it is not followed.
     */
    /**
     * The file a delete would remove, together with the base folder it lives
     * in, or null when the path leaves the computer.
     *
     * The LAST segment is NOT resolved: a symlink is deleted as the link it
     * is, never as the place it points at. Every parent folder IS resolved,
     * so `..` and a symlinked parent still cannot escape the base.
     */
    fun resolveForDelete(path: String): Pair<File, File>? {
        val asked = path.trim()
        if (asked.contains('\u0000')) return null
        val relative = asked.trimStart('/')
        val projects = projectsDir
        val base: File
        val rest: String
        when {
            relative == "projects" || relative.startsWith("projects/") -> {
                if (projects == null) return null
                base = projects.canonicalFile
                rest = relative.removePrefix("projects").trimStart('/')
            }
            relative == "root" || relative.startsWith("root/") -> {
                base = homeDir.canonicalFile
                rest = relative.removePrefix("root").trimStart('/')
            }
            else -> {
                base = rootfs.canonicalFile
                rest = relative
            }
        }
        if (!base.isDirectory) return null
        val segments = rest.split('/').filter { it.isNotBlank() }
        if (segments.isEmpty()) return base to base
        val parentRelative = segments.dropLast(1).joinToString("/")
        val dir = try {
            (if (parentRelative.isEmpty()) base else File(base, parentRelative)).canonicalFile
        } catch (e: Exception) {
            return null
        }
        if (!inside(base, dir)) return null
        return File(dir, segments.last()) to base
    }

    /** True when [path] names something that really exists (a link counts). */
    fun existsForDelete(path: String): Boolean {
        val resolved = resolveForDelete(path) ?: return false
        return java.nio.file.Files.exists(
            resolved.first.toPath(),
            java.nio.file.LinkOption.NOFOLLOW_LINKS,
        )
    }

    fun deleteOutcome(path: String, recursive: Boolean): DeleteOutcome {
        if (!ready) return DeleteOutcome.NotFound
        val resolved = resolveForDelete(path) ?: return DeleteOutcome.NotFound
        val (target, base) = resolved
        if (!java.nio.file.Files.exists(target.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            return DeleteOutcome.NotFound
        }
        if (target.path == base.path) {
            return DeleteOutcome.Refused(
                "that is the base folder of Vorv's computer ($base), and it is never deleted — " +
                    "delete what is inside it instead",
            )
        }
        // A SYMLINK is removed as the link it is. What it points at is never
        // touched, so a link out of the computer cannot empty a real folder.
        val isLink = java.nio.file.Files.isSymbolicLink(target.toPath())
        if (isLink) {
            return try {
                if (!target.delete()) {
                    DeleteOutcome.Failed("the link could not be removed")
                } else {
                    DeleteOutcome.Deleted(files = 1, dirs = 0, bytes = 0)
                }
            } catch (e: Exception) {
                DeleteOutcome.Failed(e.message ?: e.javaClass.simpleName)
            }
        }
        if (target.isDirectory && !recursive) {
            return DeleteOutcome.Refused(
                "that is a folder — deleting it needs recursive=true, which removes everything " +
                    "inside it",
            )
        }
        var files = 0
        var dirs = 0
        var bytes = 0L
        return try {
            if (target.isDirectory) {
                val budget = DeleteBudget()
                val walk = deleteTree(target, base, depth = 0, budget = budget)
                // 0.9.91: a bounded walk that stopped early is reported as the
                // failure it is, not as a successful delete of the folder.
                budget.breach?.let { why ->
                    return DeleteOutcome.Failed(why)
                }
                files += walk.files
                dirs += walk.dirs
                bytes += walk.bytes
                if (!target.delete()) {
                    return DeleteOutcome.Failed("the folder could not be removed")
                }
                dirs++
            } else {
                bytes += target.length()
                if (!target.delete()) {
                    return DeleteOutcome.Failed("the file could not be removed")
                }
                files = 1
            }
            DeleteOutcome.Deleted(files, dirs, bytes)
        } catch (e: Exception) {
            DeleteOutcome.Failed(e.message ?: e.javaClass.simpleName)
        }
    }

    /** How much was really removed by a recursive delete. */
    private data class DeletedCounts(val files: Int, val dirs: Int, val bytes: Long)

    /**
     * Remove a folder and everything inside it.
     *
     * Children are visited BEFORE their parent, so a folder is only removed
     * once it is empty. A child whose canonical path is outside [base] is a
     * symlink pointing away: the link itself is removed, but nothing it
     * points at is touched.
     *
     * 0.9.91: the walk is BOUNDED. It used to have no depth limit and no
     * entry limit, so a very deep or very large folder kept the delete
     * running until the kernel's wall ended it and the owner was told the
     * delete "timed out" — which is not what happened. The walk now stops at
     * a stated depth and a stated number of entries and says so.
     */
    private fun deleteTree(dir: File, base: File): DeletedCounts =
        deleteTree(dir, base, depth = 0, budget = DeleteBudget())

    private fun deleteTree(dir: File, base: File, depth: Int, budget: DeleteBudget): DeletedCounts {
        var files = 0
        var dirs = 0
        var bytes = 0L
        if (depth > budget.maxDepth) {
            budget.breach = "the folder is nested deeper than ${budget.maxDepth} levels, so the " +
                "delete stopped there — delete the inner folders first"
            return DeletedCounts(files, dirs, bytes)
        }
        if (!budget.take()) {
            budget.breach = "the folder holds more than ${budget.maxEntries} entries, so the delete " +
                "stopped there — delete it in smaller pieces"
            return DeletedCounts(files, dirs, bytes)
        }
        val children = dir.listFiles()?.toList().orEmpty()
        for (child in children) {
            // 0.9.91: EVERY entry counts against the budget, not only the
            // folders. The old code counted a folder when it entered it, so a
            // folder holding 200 000 FILES counted as one entry and the bound
            // never came near — the very case the bound exists for.
            if (!budget.take()) {
                budget.breach = "the folder holds more than ${budget.maxEntries} entries, so the delete " +
                    "stopped there — delete it in smaller pieces"
                return DeletedCounts(files, dirs, bytes)
            }
            // A SYMLINK is deleted as a link and never walked: following one
            // would delete the contents of the place it points at, which may
            // be outside the base this delete was allowed into.
            val isLink = java.nio.file.Files.isSymbolicLink(child.toPath())
            val canonical = try {
                child.canonicalFile
            } catch (e: Exception) {
                null
            }
            val insideBase = canonical != null && inside(base, canonical)
            if (child.isDirectory && insideBase && !isLink) {
                val sub = deleteTree(canonical!!, base, depth + 1, budget)
                files += sub.files
                dirs += sub.dirs
                bytes += sub.bytes
                if (budget.breach != null) return DeletedCounts(files, dirs, bytes)
            } else {
                if (child.isFile && insideBase && !isLink) bytes += child.length()
            }
            val wasDir = child.isDirectory
            if (child.delete()) {
                // A link is an entry, not a folder: nothing inside it went.
                if (wasDir && !isLink) dirs++ else files++
            }
        }
        return DeletedCounts(files, dirs, bytes)
    }

    /** The bounds one recursive delete works within. */
    private class DeleteBudget(
        val maxDepth: Int = 64,
        val maxEntries: Int = 20_000,
    ) {
        var entries: Int = 0
            private set

        /** Why the walk stopped, or null when it did not. */
        var breach: String? = null

        /** True when one more entry may be removed. */
        fun take(): Boolean {
            entries++
            return entries <= maxEntries
        }
    }

    /** A short version for the prompt: a few paths, or the plain line. */
    fun summary(): Summary {
        if (!ready) {
            return Summary(ready = false, home = HOME, root = ROOT, paths = emptyList(), note = NOT_READY)
        }
        val paths = ArrayList<String>()
        list(HOME).forEach { paths += it.path }
        list(ROOT).forEach { if (paths.size < SUMMARY_PATHS) paths += it.path }
        return Summary(
            ready = true,
            home = HOME,
            root = ROOT,
            paths = paths.distinct().take(SUMMARY_PATHS),
            note = null,
        )
    }

    data class Summary(
        val ready: Boolean,
        val home: String,
        val root: String,
        val paths: List<String>,
        val note: String?,
    )

    /** A guest path with exactly one leading slash, for labels. */
    private fun guestPath(path: String): String {
        val trimmed = path.trim()
        if (trimmed.isEmpty()) return HOME
        return "/" + trimmed.trim('/')
    }

    private fun inside(base: File, candidate: File): Boolean =
        candidate.path == base.path || candidate.path.startsWith(base.path + File.separator)
}
