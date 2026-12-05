package host.vorv.watchdog

import android.content.Context
import android.util.Log
import java.io.File
import java.io.RandomAccessFile

/**
 * M-7 (code review, 2026-11): one death, one report.
 *
 * The same main-process death is detected twice — binder death, then the
 * stale-heartbeat check — and each used to write its own
 * `.crash_handled_<ts>` file and relaunch. This is one time-based claim
 * instead: the first detection handles the death, and any detection inside
 * [WINDOW_MS] is the same death and does nothing.
 *
 * Internal storage, shared by both processes of the app.
 */
internal object CrashEvents {

    private const val TAG = "Vorv/CrashEvents"
    private const val DIR = "watchdog"
    private const val FILE = ".crash_handled_at"
    private const val LOCK_FILE = ".crash_handled.lock"
    private const val WINDOW_MS = 30_000L

    /** Serialises the claim inside this JVM; [lockFile] does it across processes. */
    private val claimGuard = Any()

    internal fun file(context: Context): File = File(context.filesDir, "$DIR/$FILE")

    /** The cross-process lock that serialises the claim. */
    internal fun lockFile(context: Context): File = File(context.filesDir, "$DIR/$LOCK_FILE")

    /**
     * True when this caller owns the death and must handle it; false when it
     * was already handled inside [windowMs]. An unreadable marker is treated
     * as "not handled yet" — reporting a death twice is worse than losing the
     * claim, but silently dropping a crash is worse than both.
     *
     * #35: the read-then-write used to run unlocked. The main process and the
     * `:watchdog` process both call this, so both could read "not handled" and
     * both handle the same death. The whole decision now runs under a file
     * lock on [lockFile] (the two processes share `filesDir`), inside a JVM
     * monitor as well: Java file locks are held per JVM, not per thread, so two
     * threads here would otherwise throw OverlappingFileLockException rather
     * than wait.
     */
    fun claim(context: Context, source: String, windowMs: Long = WINDOW_MS): Boolean =
        synchronized(claimGuard) {
            runCatching {
                val lock = lockFile(context)
                lock.parentFile?.mkdirs()
                RandomAccessFile(lock, "rw").use { raf ->
                    val held = raf.channel.lock()
                    try {
                        claimLocked(context, source, windowMs)
                    } finally {
                        held.release()
                    }
                }
            }.getOrElse { e ->
                // No lock, no claim: two detectors handling one death would
                // write two reports and relaunch twice.
                Log.w(TAG, "could not take the crash-claim lock: ${e.message} — not claiming")
                false
            }
        }

    private fun claimLocked(context: Context, source: String, windowMs: Long): Boolean {
        val file = file(context)
        val handledAt = if (file.exists()) {
            try {
                file.readText().lineSequence().firstOrNull()?.trim()?.toLongOrNull()
            } catch (e: Exception) {
                Log.w(TAG, "could not read the crash claim: ${e.message}")
                null
            }
        } else {
            null
        }
        val now = System.currentTimeMillis()
        // Strictly inside the window: a window of 0 means "claim every death",
        // and two claims in the same millisecond must not swallow the second.
        if (handledAt != null && now - handledAt < windowMs) return false
        // #36: "claimed" means the marker landed. Returning true after a
        // failed write recorded nothing, so every later detection claimed the
        // same death again and the one-death-one-report promise was broken.
        // If the write cannot land, this caller does not own the death; a
        // later detection with a working volume can.
        return try {
            file.parentFile?.mkdirs()
            file.writeText("$now\nsource=$source\n")
            true
        } catch (e: Exception) {
            Log.w(TAG, "could not write the crash claim: ${e.message} — not claiming")
            false
        }
    }
}
