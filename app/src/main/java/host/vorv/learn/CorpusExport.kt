package host.vorv.learn

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Step 7: the way the corpus leaves the phone.
 *
 * The file is the same JSONL [LearningLedger.exportJsonl] writes, put in a
 * folder that can be shared (Drive, email, a USB cable) and named with the
 * moment it was made, so two exports are never confused.
 *
 * Nothing here claims success on its own: every function returns what actually
 * happened, and the caller shows that text.
 */
object CorpusExport {

    const val FOLDER = "exports"

    data class Result(
        val ok: Boolean,
        val file: File?,
        val rows: Int,
        val message: String,
    )

    fun folder(context: Context): File =
        File(context.filesDir, FOLDER).apply { if (!exists() && !mkdirs()) { /* reported by the caller */ } }

    /**
     * A-262: the SHA-256 of every JSONL export in [dir]. A GPU bundle names
     * the ledger export it trained on; this is the set the phone can compare
     * that claim against instead of recording it unread.
     */
    fun fingerprints(dir: File): Set<String> =
        (dir.listFiles { f -> f.isFile && f.name.endsWith(".jsonl") } ?: emptyArray())
            .map { file -> sha256Of(file) }
            .toSet()

    /**
     * A-262: a streaming digest. `readBytes()` held a whole export in memory,
     * so one large ledger could fail an import the phone should accept.
     */
    private fun sha256Of(file: File): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered(64 * 1024).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun write(context: Context, jsonl: String, rows: Int, now: Long = System.currentTimeMillis()): Result {
        if (jsonl.isBlank() || rows <= 0) {
            // nothing to teach: refuse before touching the folder, so no
            // zero-byte file can be mistaken for a real export later
            return Result(false, null, rows, "The ledger is empty, so there is nothing to export.")
        }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(now))
        val target = try {
            reserve(folder(context), stamp)
        } catch (t: Throwable) {
            return Result(false, null, rows, "Could not save the training file: ${t.message ?: t.javaClass.simpleName}")
        }
        return writeInto(target, jsonl, rows)
    }

    /**
     * A name no other export holds.
     *
     * `File.createNewFile` "atomically creates a new, empty file named by this
     * abstract pathname if and only if a file with this name does not yet
     * exist", so two exports in the same second cannot take one name: the
     * second gets `-2`, the third `-3`, and the first file is never
     * overwritten. The reserved empty file is the one [writeInto] replaces.
     */
    private fun reserve(folder: File, stamp: String): File {
        var n = 1
        while (true) {
            val name = if (n == 1) "ledger-$stamp.jsonl" else "ledger-$stamp-$n.jsonl"
            val candidate = File(folder, name)
            if (candidate.createNewFile()) return candidate
            n++
        }
    }

    /**
     * Writes the whole export to [target] in one rename.
     *
     * The share sheet and any file manager can read this path while it
     * exists, so the document is staged in a synced part file and renamed over
     * it: a reader sees the previous export or the new one, never half of
     * either. Internal so a test can hold the old file open across a
     * replacement of the same path; [write] always picks the name first.
     */
    internal fun writeInto(target: File, jsonl: String, rows: Int): Result = try {
        writeAtomically(target, jsonl)
        val written = target.length()
        if (written <= 0L) {
            target.delete()
            Result(false, null, rows, "The training file came out empty, so it was not kept.")
        } else {
            Result(
                true,
                target,
                rows,
                "Saved $rows rows (${written / 1024} KB) as ${target.name}.",
            )
        }
    } catch (t: Throwable) {
        target.delete()
        Result(false, null, rows, "Could not save the training file: ${t.message ?: t.javaClass.simpleName}")
    }

    /** A share sheet for [file], or null when the system has nothing to share with. */
    fun shareIntent(context: Context, file: File): Intent? {
        val uri: Uri = try {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        } catch (t: Throwable) {
            return null
        }
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "application/json"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, file.name)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(send, "Send the training file").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }
}
