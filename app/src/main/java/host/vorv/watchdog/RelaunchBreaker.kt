package host.vorv.watchdog

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * #122: the watchdog's relaunch circuit breaker.
 *
 * The timestamps used to live in a `val` in the companion object, so a crash
 * loop that also killed the watchdog process forgot every relaunch and started
 * the count again — the breaker could never trip across restarts. They now
 * live in a file that survives the process, written through a staging file so
 * a kill mid-write cannot corrupt the history (a corrupt history would reset
 * the breaker, which is exactly the failure this exists to stop).
 *
 * The watchdog is one process, so a JVM monitor is enough; the file is replaced
 * atomically so a reader sees the previous list or the new one.
 */
internal class RelaunchBreaker(
    private val file: File,
    private val maxRelaunches: Int = MAX_RELAUNCHES,
    private val windowMs: Long = RELAUNCH_WINDOW_MS,
) {

    private val guard = Any()

    /** True when this relaunch is allowed, and records it; false past the cap. */
    fun allow(now: Long = System.currentTimeMillis()): Boolean = synchronized(guard) {
        val recent = read().filter { now - it <= windowMs }.toMutableList()
        if (recent.size >= maxRelaunches) {
            write(recent)
            return false
        }
        recent += now
        write(recent)
        true
    }

    private fun read(): List<Long> {
        if (!file.isFile) return emptyList()
        return try {
            file.readLines().mapNotNull { it.trim().toLongOrNull() }
        } catch (e: IOException) {
            // An unreadable history is treated as empty: refusing to relaunch a
            // living app forever is worse than one extra relaunch attempt.
            emptyList()
        }
    }

    private fun write(times: List<Long>) {
        val dir = file.parentFile ?: throw IOException("no directory for ${file.path}")
        dir.mkdirs()
        val staging = File(dir, file.name + ".tmp")
        try {
            FileOutputStream(staging).use { out ->
                out.write(times.joinToString("\n").toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            try {
                Files.move(
                    staging.toPath(),
                    file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (e: AtomicMoveNotSupportedException) {
                // A plain copy would reintroduce the torn-write window; keep the
                // previous file (and therefore the previous count) instead.
                throw IOException("cannot atomically replace ${file.path}", e)
            }
        } finally {
            if (staging.exists()) staging.delete()
        }
    }

    companion object {
        const val MAX_RELAUNCHES = 5
        const val RELAUNCH_WINDOW_MS = 10 * 60_000L
    }
}
