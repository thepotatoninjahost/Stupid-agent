package host.vorv

import android.content.Context
import java.io.File

/**
 * The file half of "Delete ALL Vorv data".
 *
 * [AgentViewModel.clearAllData] owns the database and the preferences. These
 * are the folders on disk that belong to the agent, kept in one place so the
 * wipe's claims can be tested without a ViewModel or a device.
 */
object DataWipe {

    /** The trained brain: brain.txt, the tokenizer, every generation and its eval. */
    fun brainRoot(context: Context): File = File(context.filesDir, "brain")

    /** The training-ledger JSONL exports ([host.vorv.learn.CorpusExport.FOLDER]). */
    fun exportsRoot(context: Context): File = File(context.filesDir, "exports")

    /**
     * #169: the wipe used to clear the database and keep the trained brain and
     * every exported ledger on disk, while the dialog called itself total.
     * Returns the paths that actually existed and were removed, so a caller
     * reports what happened instead of assuming it.
     */
    fun wipeBrainAndExports(context: Context): List<File> =
        delete(brainRoot(context), exportsRoot(context))

    /**
     * #182: the diagnostic state the wipe missed. `crash_logs`, `watchdog`,
     * `healer` and `crash_repairs` are directories under the external files
     * dir; the watchdog's heartbeat moved to internal storage in M6; and
     * [BootTracer] keeps the boot traces, the crash counter and the install id
     * at the root of both. Returns what actually existed and was removed.
     */
    fun wipeDiagnostics(context: Context): List<File> {
        val roots = mutableListOf<File>()
        context.getExternalFilesDir(null)?.let { ext ->
            for (name in listOf("crash_logs", "watchdog", "healer", "crash_repairs")) {
                roots += File(ext, name)
            }
        }
        // M6 moved the heartbeat here; the wipe kept deleting only the
        // external copy that no longer exists.
        roots += File(context.filesDir, "watchdog")
        return delete(*roots.toTypedArray()) + BootTracer.wipe(context)
    }

    private fun delete(vararg roots: File): List<File> =
        roots.filter { it.exists() && it.deleteRecursively() }
}
