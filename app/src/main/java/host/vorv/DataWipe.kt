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

    private fun delete(vararg roots: File): List<File> =
        roots.filter { it.exists() && it.deleteRecursively() }
}
