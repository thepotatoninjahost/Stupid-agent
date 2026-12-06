package host.vorv.learn

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.zip.CRC32

/**
 * Step 8: generations on disk, one directory per generation.
 *
 * A generation is a byte-identical set of weight floats plus the config that
 * produced them. Loading verifies the magic, the format, the parameter count
 * and a CRC32 of the payload, so a truncated or partial file cannot be served
 * as if it were a real model.
 *
 * `weights.bin` is written to a `.part` file, synced, and renamed into place
 * only when complete; `active` is replaced the same way, and so is
 * `manifest.json`. The manifest is descriptive only — `load` never reads it —
 * but it is replaced through the same part-file rename (#149), so a crash
 * while writing it leaves the previous manifest intact instead of truncating
 * it in place.
 *
 * Neither direction holds the file in memory: save writes through one 64 KB
 * window and load parses straight from the file after a streaming checksum
 * pass. A model that fits on disk must also fit in the heap next to its own
 * weights, and the earlier versions did not.
 */
object WeightsStore {

    const val MAGIC = 0x564F5256 // "VORV"
    const val FORMAT = 1
    const val WEIGHTS = "weights.bin"
    const val MANIFEST = "manifest.json"
    const val ACTIVE = "active"

    data class Meta(
        val generation: Int,
        val created: Long,
        val trainLoss: Double,
        val valLoss: Double,
        val corpusRows: Int,
        val steps: Int,
        val seed: Long,
        val note: String = "",
    )

    data class Saved(val dir: File, val bytes: Long, val sha256: String)

    class BadGeneration(message: String) : Exception(message)

    fun dirFor(root: File, generation: Int): File {
        require(generation >= 1) { "generation must be at least 1" }
        return File(root, "gen-$generation")
    }

    fun save(root: File, core: VorvCore, meta: Meta): Saved {
        require(meta.generation >= 1) { "generation must be at least 1" }
        val dir = dirFor(root, meta.generation)
        if (!dir.exists() && !dir.mkdirs()) throw java.io.IOException("cannot create ${dir.path}")
        val part = File(dir, "$WEIGHTS.part")
        val crc = CRC32()
        FileOutputStream(part).use { fos ->
            // One 64 KB window, not four copies of the model. The old version
            // built the whole payload in a ByteArrayOutputStream, copied it out
            // with toByteArray(), wrote that, then read the file back whole to
            // hash it, so weights + buffer + copy + read-back were all alive at
            // once: an XLARGE save needed more heap than the phone has.
            val buffered = BufferedOutputStream(fos, 1 shl 16)
            val out = DataOutputStream(CrcOutput(buffered, crc))
            out.writeInt(MAGIC)
            out.writeInt(FORMAT)
            val c = core.config
            out.writeUTF(c.name)
            for (v in intArrayOf(c.vocab, c.d, c.layers, c.heads, c.kvHeads, c.ff, c.ctx)) out.writeInt(v)
            out.writeInt(core.params.size)
            val chunk = ByteBuffer.allocate(64 * 1024)
            for (p in core.params) {
                out.writeInt(p.size)
                var i = 0
                while (i < p.size) {
                    chunk.clear()
                    while (i < p.size && chunk.remaining() >= 4) {
                        chunk.putFloat(p.data[i])
                        i++
                    }
                    out.write(chunk.array(), 0, chunk.position())
                }
            }
            out.flush()
            // The checksum trailer sits outside the checksum, exactly as before.
            buffered.write(ByteBuffer.allocate(8).putLong(crc.value).array())
            buffered.flush()
            fos.fd.sync()
        }
        val digest = sha256(part)
        val target = File(dir, WEIGHTS)
        replaceAtomically(part, target)
        // #149: a part-file rename, not writeText on the live path, so a kill
        // here cannot leave a half-written manifest behind.
        try {
            writeAtomically(File(dir, MANIFEST), manifestJson(core, meta, target.length(), digest))
        } catch (e: java.io.IOException) {
            throw java.io.IOException(
                "generation ${meta.generation} weights were saved, but its manifest could not be written: ${e.message}",
                e,
            )
        }
        return Saved(dir, target.length(), digest)
    }

    fun load(root: File, generation: Int): VorvCore {
        val file = File(dirFor(root, generation), WEIGHTS)
        if (!file.exists()) throw BadGeneration("generation $generation has no $WEIGHTS at ${file.path}")
        val length = file.length()
        if (length < 32) throw BadGeneration("generation $generation is only $length bytes: not a model")
        verifyChecksum(file, generation, length - 8)
        // Parsed straight from the file. The old version held the file as a
        // ByteArray and then copied everything but the trailer into a second
        // array, so loading needed twice the file's size in heap before the
        // weights themselves were even allocated.
        DataInputStream(BufferedInputStream(FileInputStream(file), 1 shl 16)).use { input ->
            if (input.readInt() != MAGIC) throw BadGeneration("generation $generation is not a Vorv model (bad magic)")
            val format = input.readInt()
            if (format != FORMAT) throw BadGeneration("generation $generation uses format $format, this build reads $FORMAT")
            val name = input.readUTF()
            val vocab = input.readInt()
            val d = input.readInt()
            val layers = input.readInt()
            val heads = input.readInt()
            val kvHeads = input.readInt()
            val ff = input.readInt()
            val ctx = input.readInt()
            // #150: the file's own numbers are checked before a single array
            // is allocated. A valid CRC says the bytes are intact, not that
            // the dimensions are a model this build can hold; a hand-made or
            // imported generation could otherwise allocate until the app dies.
            refuseAbsurdDims(generation, name, vocab, d, layers, heads, kvHeads, ff, ctx)?.let {
                throw BadGeneration(it)
            }
            val config = try {
                VorvCore.CoreConfig(vocab, d, layers, heads, kvHeads, ff, ctx, name)
            } catch (e: IllegalArgumentException) {
                throw BadGeneration("generation $generation has an impossible config ($name): ${e.message}")
            }
            val params = VorvCore.paramCount(config)
            if (params > MAX_PARAMS) {
                throw BadGeneration(
                    "generation $generation ($name) needs $params parameters, more than the $MAX_PARAMS " +
                        "this build can hold; refusing it before allocating anything.",
                )
            }
            val count = input.readInt()
            val core = VorvCore(config)
            if (count != core.params.size) {
                throw BadGeneration("generation $generation stores $count tensors, config ${config.name} needs ${core.params.size}")
            }
            for (p in core.params) {
                val n = input.readInt()
                if (n != p.size) throw BadGeneration("tensor size $n does not match ${p.size} for ${config.name}")
                for (i in 0 until n) p.data[i] = input.readFloat()
            }
            for (p in core.params) for (v in p.data) {
                if (!v.isFinite()) throw BadGeneration("generation $generation contains a non-finite weight")
            }
            return core
        }
    }

    fun setActive(root: File, generation: Int) {
        val part = File(root, "$ACTIVE.part")
        FileOutputStream(part).use { fos ->
            fos.write(generation.toString().toByteArray())
            fos.fd.sync()
        }
        replaceAtomically(part, File(root, ACTIVE))
    }

    fun active(root: File): Int? {
        val f = File(root, ACTIVE)
        if (!f.exists()) return null
        // Unreadable (a directory in its place, no permission) is no active
        // generation, not a crash.
        val text = try { f.readText() } catch (e: java.io.IOException) { null } ?: return null
        val n = text.trim().toIntOrNull() ?: return null
        // dirFor requires >= 1; outside that range is a corrupt pointer.
        return if (n >= 1 && File(dirFor(root, n), WEIGHTS).exists()) n else null
    }

    fun generations(root: File): List<Int> =
        (root.listFiles() ?: emptyArray())
            .filter { it.isDirectory && it.name.startsWith("gen-") && File(it, WEIGHTS).exists() }
            .mapNotNull { it.name.removePrefix("gen-").toIntOrNull() }
            .sorted()

    /**
     * One streaming pass over the body through a fixed buffer, then the stored
     * trailer is compared with the computed CRC. 64 KB of heap whatever the
     * model size; the old version read the whole file and copied it to strip
     * the trailer before it could check anything.
     */
    private fun verifyChecksum(file: File, generation: Int, bodyLength: Long) {
        val crc = CRC32()
        FileInputStream(file).use { input ->
            val buffer = ByteArray(64 * 1024)
            var remaining = bodyLength
            while (remaining > 0) {
                val wanted = minOf(buffer.size.toLong(), remaining).toInt()
                val read = input.read(buffer, 0, wanted)
                if (read <= 0) {
                    throw BadGeneration(
                        "generation $generation ended early: ${bodyLength - remaining} of $bodyLength bytes",
                    )
                }
                crc.update(buffer, 0, read)
                remaining -= read
            }
            val trailer = ByteArray(8)
            var got = 0
            while (got < trailer.size) {
                val read = input.read(trailer, got, trailer.size - got)
                if (read <= 0) break
                got += read
            }
            if (got != trailer.size) throw BadGeneration("generation $generation has no checksum trailer")
            var stored = 0L
            for (b in trailer) stored = (stored shl 8) or (b.toLong() and 0xFF)
            if (stored != crc.value) {
                throw BadGeneration("generation $generation failed its checksum (stored $stored, computed ${crc.value})")
            }
        }
    }

    // #150: the largest dimensions this build can actually represent. The top
    // of the ladder is XLARGE (vocab 8192, d 1024, layers 10, ff 2731, ctx
    // 1024); a file this far above it is not a model to allocate on a phone.
    private const val MAX_VOCAB = 262_144
    private const val MAX_D = 8_192
    private const val MAX_LAYERS = 256
    private const val MAX_HEADS = 256
    private const val MAX_FF = 65_536
    private const val MAX_CTX = 1_048_576
    private const val MAX_PARAMS = 250_000_000L

    /** #150: the honest reason these dimensions are not loadable, or null. */
    private fun refuseAbsurdDims(
        generation: Int,
        name: String,
        vocab: Int,
        d: Int,
        layers: Int,
        heads: Int,
        kvHeads: Int,
        ff: Int,
        ctx: Int,
    ): String? {
        val over = ArrayList<String>()
        fun check(label: String, value: Int, max: Int) {
            if (value < 1 || value > max) over += "$label=$value (limit 1..$max)"
        }
        check("vocab", vocab, MAX_VOCAB)
        check("d", d, MAX_D)
        check("layers", layers, MAX_LAYERS)
        check("heads", heads, MAX_HEADS)
        check("kvHeads", kvHeads, MAX_HEADS)
        check("ff", ff, MAX_FF)
        check("ctx", ctx, MAX_CTX)
        if (over.isEmpty()) return null
        return "generation $generation ($name) describes a model this build cannot load: " +
            "${over.joinToString(", ")}; refusing it before allocating anything."
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered(1 shl 16).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun manifestJson(core: VorvCore, meta: Meta, bytes: Long, sha: String): String {
        val c = core.config
        val note = meta.note.replace("\\", "\\\\").replace("\"", "\\\"")
        return buildString {
            append("{\n")
            append("  \"generation\": ${meta.generation},\n")
            append("  \"created\": ${meta.created},\n")
            append("  \"config\": {\"name\": \"${c.name}\", \"vocab\": ${c.vocab}, \"d\": ${c.d}, \"layers\": ${c.layers}, ")
            append("\"heads\": ${c.heads}, \"kvHeads\": ${c.kvHeads}, \"ff\": ${c.ff}, \"ctx\": ${c.ctx}},\n")
            append("  \"params\": ${core.parameterCount},\n")
            append("  \"trainLoss\": ${meta.trainLoss},\n")
            append("  \"valLoss\": ${meta.valLoss},\n")
            append("  \"corpusRows\": ${meta.corpusRows},\n")
            append("  \"steps\": ${meta.steps},\n")
            append("  \"seed\": ${meta.seed},\n")
            append("  \"bytes\": $bytes,\n")
            append("  \"sha256\": \"$sha\",\n")
            append("  \"note\": \"$note\"\n")
            append("}\n")
        }
    }
}

/** Passes bytes through and folds them into [crc] on the way. */
private class CrcOutput(out: OutputStream, private val crc: CRC32) : FilterOutputStream(out) {
    override fun write(b: Int) {
        out.write(b)
        crc.update(b)
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        out.write(b, off, len)
        crc.update(b, off, len)
    }
}
