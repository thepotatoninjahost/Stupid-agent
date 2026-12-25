package host.vorv.llm

import android.content.Context
import java.io.File

/**
 * Deletes the on-phone model weights from a device that already pulled them.
 *
 * The owner removed the local model on 2026-12-25. OmniCoder-9B was 5.31 GB on
 * disk, plus the Qwen 7B/3B weights older builds used. Nothing in this build
 * reads them any more, so every boot clears the folders the SDK and the old
 * downloader wrote. Deleting a missing folder is not an error.
 */
object LocalModelFiles {

    /** Where the GenieX runtime and the old downloader put weights. */
    private val DIRS = listOf("geniex", "models")

    /** Bytes freed by the last [removeAll], for the boot report. */
    @Volatile
    var lastFreedBytes: Long = 0L
        private set

    fun removeAll(context: Context) {
        val files = context.filesDir ?: return
        var freed = 0L
        for (name in DIRS) {
            val dir = File(files, name)
            if (!dir.exists()) continue
            freed += sizeOf(dir)
            host.vorv.tools.Attempt.of("deleting leftover on-phone model weights in ${dir.path}") {
                dir.deleteRecursively()
            }
        }
        lastFreedBytes = freed
    }

    private fun sizeOf(dir: File): Long {
        if (dir.isFile) return dir.length()
        val children = dir.listFiles() ?: return 0L
        var total = 0L
        for (child in children) total += sizeOf(child)
        return total
    }
}
