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
 * Two places only: this computer and the phone folder the owner picked. A path
 * that leaves the computer's root — by `..` or by a symlink — is refused, never
 * resolved.
 */
class ComputerFiles(
    private val rootfs: File,
    private val homeDir: File = File(rootfs.parentFile ?: rootfs, "home"),
) {

    companion object {
        /** The owner's home inside the computer. */
        const val HOME = "/root"
        /** The computer's root. */
        const val ROOT = "/"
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
            return ComputerFiles(File(linux, "rootfs"), File(linux, "home"))
        }
    }

    /** True when the computer's file system exists on disk. */
    val ready: Boolean get() = rootfs.isDirectory

    /** One plain line when the computer cannot be read, or null when it can. */
    fun note(): String? = if (ready) null else NOT_READY

    /** The label that says which side is being read, with the real path. */
    fun label(path: String): String = "Vorv's computer · ${guestPath(path)}"

    /**
     * The file for [path], or null when the path leaves the computer.
     * `canonicalFile` resolves `..` and symlinks, so the prefix check is made
     * on the file that would really be opened.
     */
    fun resolve(path: String): File? {
        val asked = path.trim()
        if (asked.contains('\u0000')) return null
        val base = try {
            rootfs.canonicalFile
        } catch (e: Exception) {
            return null
        }
        if (!base.isDirectory) return null
        val relative = asked.trimStart('/')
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
            return if (inside(home, candidate)) candidate else null
        }
        val candidate = try {
            (if (relative.isEmpty()) base else File(base, relative)).canonicalFile
        } catch (e: Exception) {
            return null
        }
        return if (inside(base, candidate)) candidate else null
    }

    fun list(path: String = HOME): List<ComputerEntry> {
        if (!ready) return emptyList()
        val rootBase = try {
            rootfs.canonicalFile
        } catch (e: Exception) {
            return emptyList()
        }
        val dir = resolve(path) ?: return emptyList()
        if (!dir.isDirectory) return emptyList()
        // A listing inside the guest home is labelled /root/..., because that is
        // the path the guest used; the rest of the system keeps its own paths.
        val homeBase = try {
            homeDir.canonicalFile
        } catch (e: Exception) {
            null
        }
        val inHome = homeBase != null &&
            (dir.path == homeBase.path || dir.path.startsWith(homeBase.path + File.separator))
        val base = if (inHome) homeBase!! else rootBase
        val prefix = if (inHome) HOME else ROOT
        val children = dir.listFiles()?.toList().orEmpty()
        return children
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
            .sortedWith(compareByDescending<ComputerEntry> { it.isDir }.thenBy { it.path })
            .take(MAX_ENTRIES)
    }

    fun read(path: String, maxBytes: Int = MAX_READ_BYTES): String? {
        if (!ready) return null
        val file = resolve(path) ?: return null
        if (!file.isFile) return null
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
                String(buffer.toByteArray(), Charsets.UTF_8)
            }
        } catch (e: Exception) {
            null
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
