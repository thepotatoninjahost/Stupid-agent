package host.vorv.llm

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * The v0.4.0 model directory that every boot deletes.
 *
 * A device upgraded from v0.4.0 can still hold a multi-GB GGUF under
 * `filesDir/models`, and `File.deleteRecursively` is one blocking syscall per
 * file: doing it on the thread that is drawing the first frame is an ANR
 * (#178/A-1). This is a `suspend` function so the boot call sites cannot
 * quietly go back to doing the delete inline.
 *
 * [delete] is injectable so a test can see which thread the delete runs on;
 * production always uses [File.deleteRecursively].
 */
internal object LegacyModels {

    fun dir(filesDir: File): File = File(filesDir, "models")

    /** Deletes the legacy directory on a worker thread. True when it is gone. */
    suspend fun remove(filesDir: File, delete: (File) -> Boolean = File::deleteRecursively): Boolean =
        withContext(Dispatchers.IO) {
            val legacy = dir(filesDir)
            if (!legacy.exists()) return@withContext true
            try {
                delete(legacy)
            } catch (e: Exception) {
                android.util.Log.w("VorvModel", "could not remove the legacy model directory: ${e.message}")
                false
            }
        }
}
