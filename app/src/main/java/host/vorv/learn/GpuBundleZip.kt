package host.vorv.learn

import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.zip.ZipFile

/**
 * Unwraps the zip the GPU run hands back.
 *
 * The model file is copied out while it is being hashed in the same pass, so
 * the fingerprint describes exactly the bytes that ended up on disk. The copy
 * lives in a `.part` file until every entry of the bundle has been read and the
 * manifest and model are both present; only then is it synced and renamed into
 * place, so an aborted read or a killed process can never leave a truncated
 * model at the path a later import would serve from (#68).
 */
object GpuBundleZip {

    /**
     * M-2 (code review, 2026-11): an import is a file the owner picked, so its
     * size is a ceiling to check, not a promise. An entry can lie about its
     * size, so the model copy also stops counting past [MAX_MODEL_BYTES].
     */
    private const val MAX_ARCHIVE_BYTES = 12L * 1024 * 1024 * 1024
    private const val MAX_MODEL_BYTES = 12L * 1024 * 1024 * 1024
    private const val MAX_SIDECAR_BYTES = 1L * 1024 * 1024

    sealed class Result {
        class Ok(val bundle: GpuImport.Bundle, val model: File) : Result()
        class Failed(val message: String) : Result()
    }

    fun read(zip: File, modelOut: File): Result {
        if (!zip.isFile) return Result.Failed("There is no file at ${zip.path} to import.")
        if (zip.length() == 0L) return Result.Failed("${zip.name} is empty (0 bytes), so it holds nothing.")
        if (zip.length() > MAX_ARCHIVE_BYTES) {
            val gb = "%.1f".format(zip.length() / (1024.0 * 1024.0 * 1024.0))
            return Result.Failed(
                "${zip.name} is $gb GB; the largest bundle Vorv imports is " +
                    "${MAX_ARCHIVE_BYTES / (1024 * 1024 * 1024)} GB. Nothing was imported.",
            )
        }
        val archive = try {
            ZipFile(zip)
        } catch (t: Throwable) {
            return Result.Failed("${zip.name} is not a zip file (${t.message}). Nothing was imported.")
        }
        archive.use { open ->
            val dir = modelOut.absoluteFile.parentFile ?: File(".").absoluteFile
            if (!dir.isDirectory && !dir.mkdirs()) {
                return Result.Failed(
                    "The model inside ${zip.name} could not be staged at ${dir.path}. " +
                        "Nothing was imported.",
                )
            }
            // Every exit below — success, a refused sidecar, a missing manifest
            // — passes through this cleanup. After a successful rename the part
            // is gone, so the delete is a no-op.
            val part = File(dir, "${modelOut.name}.part")
            try {
                var manifestText: String? = null
                var metricsText: String? = null
                var modelEntry: String? = null
                var modelBytes = 0L
                var digestHex: String? = null

                for (entry in open.entries()) {
                    val name = entry.name
                    if (entry.isDirectory) continue
                    val base = name.substringAfterLast('/')
                    when {
                        base == GpuImport.MANIFEST && manifestText == null -> {
                            if (entry.size > MAX_SIDECAR_BYTES || entry.size < 0) {
                                return Result.Failed(
                                    "${zip.name} has an oversized or unreadable manifest " +
                                        "(${entry.size} bytes); the limit is ${MAX_SIDECAR_BYTES / (1024 * 1024)} MB. " +
                                        "Nothing was imported.",
                                )
                            }
                            manifestText = readCapped(open.getInputStream(entry), MAX_SIDECAR_BYTES)
                                ?: return Result.Failed(
                                    "${zip.name} has an oversized or unreadable manifest " +
                                        "(more than ${MAX_SIDECAR_BYTES / (1024 * 1024)} MB). " +
                                        "Nothing was imported.",
                                )
                        }

                        base == GpuImport.METRICS && metricsText == null -> {
                            if (entry.size > MAX_SIDECAR_BYTES || entry.size < 0) {
                                return Result.Failed(
                                    "${zip.name} has oversized or unreadable metrics " +
                                        "(${entry.size} bytes); the limit is ${MAX_SIDECAR_BYTES / (1024 * 1024)} MB. " +
                                        "Nothing was imported.",
                                )
                            }
                            metricsText = readCapped(open.getInputStream(entry), MAX_SIDECAR_BYTES)
                                ?: return Result.Failed(
                                    "${zip.name} has an oversized or unreadable metrics " +
                                        "(more than ${MAX_SIDECAR_BYTES / (1024 * 1024)} MB). " +
                                        "Nothing was imported.",
                                )
                        }

                        base.endsWith(".gguf") -> {
                            // #69: a second model used to be skipped without a
                            // word. Which one to serve is ambiguous, so refuse.
                            if (modelEntry != null) {
                                return Result.Failed(
                                    "${zip.name} holds more than one .gguf model ($modelEntry and $name); " +
                                        "which one to serve is ambiguous, so nothing was imported.",
                                )
                            }
                            if (entry.size > MAX_MODEL_BYTES) {
                                return Result.Failed(
                                    "The model inside ${zip.name} claims ${entry.size} bytes; the largest " +
                                        "Vorv imports is ${MAX_MODEL_BYTES / (1024 * 1024 * 1024)} GB. " +
                                        "Nothing was imported.",
                                )
                            }
                            modelEntry = name
                            val digest = MessageDigest.getInstance("SHA-256")
                            val counted = try {
                                open.getInputStream(entry).use { input ->
                                    FileOutputStream(part).use { out ->
                                        val buffer = ByteArray(1 shl 16)
                                        var written = 0L
                                        while (true) {
                                            val read = input.read(buffer)
                                            if (read <= 0) break
                                            // #69: check BEFORE writing, so the
                                            // file never exceeds the cap by a
                                            // whole buffer before the stop.
                                            if (written + read > MAX_MODEL_BYTES) {
                                                throw java.io.IOException(
                                                    "the model is larger than ${MAX_MODEL_BYTES / (1024 * 1024 * 1024)} GB"
                                                )
                                            }
                                            digest.update(buffer, 0, read)
                                            out.write(buffer, 0, read)
                                            written += read
                                        }
                                        out.fd.sync()
                                        written
                                    }
                                }
                            } catch (t: Throwable) {
                                return Result.Failed(
                                    "The model inside ${zip.name} could not be written " +
                                        "(${t.javaClass.simpleName}: ${t.message}). Nothing was imported."
                                )
                            }
                            modelBytes = counted
                            digestHex = digest.digest().joinToString("") { "%02x".format(it) }
                        }
                    }
                }

                val manifest = manifestText
                    ?: return Result.Failed(
                        "${zip.name} has no ${GpuImport.MANIFEST} in it, so it is not a Vorv GPU bundle."
                    )
                val model = modelEntry
                    ?: return Result.Failed(
                        "${zip.name} has no .gguf model in it, so there is nothing to serve."
                    )
                try {
                    replaceAtomically(part, modelOut.absoluteFile)
                } catch (t: Throwable) {
                    return Result.Failed(
                        "The model inside ${zip.name} could not be put in place " +
                            "(${t.javaClass.simpleName}: ${t.message}). Nothing was imported."
                    )
                }
                return Result.Ok(
                    GpuImport.Bundle(
                        manifestText = manifest,
                        metricsText = metricsText,
                        modelName = model.substringAfterLast('/'),
                        modelBytes = modelBytes,
                        modelSha256 = digestHex ?: "",
                    ),
                    modelOut,
                )
            } finally {
                part.delete()
            }
        }
    }

    /**
     * Reads a small sidecar file with a HARD ceiling. The size in a zip's
     * central directory is only a claim: a file that inflates past [limit] is
     * refused instead of being read into the heap.
     *
     * The cap counts at most [limit] decompressed BYTES and only then decodes
     * them; counting decoded characters would let a sidecar hand back more
     * bytes than the constant name promised before the stop was noticed.
     */
    private fun readCapped(input: java.io.InputStream, limit: Long): String? =
        input.use { stream ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(8 * 1024)
            var total = 0L
            while (true) {
                val n = stream.read(buf)
                if (n <= 0) break
                total += n
                if (total > limit) return null
                out.write(buf, 0, n)
            }
            out.toString("UTF-8")
        }
}
