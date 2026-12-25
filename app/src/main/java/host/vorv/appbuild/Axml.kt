package host.vorv.appbuild

import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * Rewrites the two identity strings inside a compiled Android manifest.
 *
 * The template APK's manifest is binary XML (AXML): a chunk header, a string
 * pool, then node chunks. Attributes point at strings **by index**, so changing
 * a value in place is safe and moving bytes is not. This writer rebuilds only
 * the string pool, keeps every index and every order, and leaves the node
 * chunks untouched. `host.vorv.app.Main` is a separate pool entry, so the
 * launcher class keeps its name while the package changes.
 *
 * Tested against the real `template.apk` in the unit tests: 26 strings, the
 * package and label replaced, every other value byte-equal.
 */
object Axml {

    private const val TYPE_STRING_POOL = 0x0001
    private const val UTF8_FLAG = 0x0100
    private const val HEADER_BYTES = 8

    fun strings(manifest: ByteArray): List<String> {
        val pool = findPool(manifest)
        return readPool(manifest, pool)
    }

    /**
     * Replace whole string values. Every key must appear exactly once: a
     * missing or duplicated target means the template changed under us, and a
     * guessed edit to a manifest is how an install fails at the user's phone.
     */
    fun rewrite(manifest: ByteArray, replacements: Map<String, String>): ByteArray {
        if (replacements.isEmpty()) return manifest
        val values = strings(manifest)
        for ((from, _) in replacements) {
            val hits = values.count { it == from }
            require(hits == 1) {
                if (hits == 0) "the manifest has no string \"$from\"" else "\"$from\" appears $hits times"
            }
        }
        val pool = findPool(manifest)
        val newValues = values.map { replacements[it] ?: it }
        val newPool = writePool(newValues)

        val oldPoolSize = u32(manifest, pool.offset + 4)
        val rest = manifest.copyOfRange(pool.offset + oldPoolSize, manifest.size)
        val out = ByteArray(HEADER_BYTES + newPool.size + rest.size)
        manifest.copyInto(out, 0, 0, HEADER_BYTES)
        newPool.copyInto(out, HEADER_BYTES)
        rest.copyInto(out, HEADER_BYTES + newPool.size)
        writeU32(out, 4, out.size)
        return out
    }

    private data class Pool(val offset: Int)

    private fun findPool(manifest: ByteArray): Pool {
        require(manifest.size >= HEADER_BYTES + 8) { "not a compiled manifest: too short" }
        var at = HEADER_BYTES
        while (at + 8 <= manifest.size) {
            val type = u16(manifest, at)
            val size = u32(manifest, at + 4)
            if (size < 8 || at + size > manifest.size) {
                throw IllegalArgumentException("a manifest chunk at $at has an impossible size $size")
            }
            if (type == TYPE_STRING_POOL) return Pool(at)
            at += size
        }
        throw IllegalArgumentException("the manifest has no string pool")
    }

    private fun readPool(manifest: ByteArray, pool: Pool): List<String> {
        val at = pool.offset
        val headerSize = u16(manifest, at + 2)
        val count = u32(manifest, at + 8)
        val flags = u32(manifest, at + 16)
        val stringsStart = u32(manifest, at + 20)
        val utf8 = flags and UTF8_FLAG != 0
        val base = at + stringsStart
        return (0 until count).map { i ->
            val offset = u32(manifest, at + headerSize + i * 4)
            if (utf8) readUtf8(manifest, base + offset) else readUtf16(manifest, base + offset)
        }
    }

    private fun readUtf16(bytes: ByteArray, at: Int): String {
        var length = u16(bytes, at)
        var cursor = at + 2
        if (length and 0x8000 != 0) {
            length = ((length and 0x7FFF) shl 16) or u16(bytes, cursor)
            cursor += 2
        }
        val chars = CharArray(length) { i -> (u16(bytes, cursor + i * 2)).toChar() }
        return String(chars)
    }

    private fun readUtf8(bytes: ByteArray, at: Int): String {
        var cursor = at
        var first = bytes[cursor].toInt() and 0xFF
        cursor++
        var length: Int
        if (first and 0x80 != 0) {
            length = ((first and 0x7F) shl 8) or (bytes[cursor].toInt() and 0xFF)
            cursor++
        } else {
            length = first
        }
        first = bytes[cursor].toInt() and 0xFF
        cursor++
        if (first and 0x80 != 0) cursor++
        val out = String(bytes, cursor, length, Charsets.UTF_8)
        return out
    }

    /** One UTF-16 pool, same count and order, no styles. */
    private fun writePool(values: List<String>): ByteArray {
        val encoded = values.map { encodeUtf16(it) }
        val stringsStart = 28 + values.size * 4
        val dataSize = encoded.sumOf { it.size }
        val padded = (4 - dataSize % 4) % 4
        val size = stringsStart + dataSize + padded
        val out = ByteArray(size)
        writeU16(out, 0, TYPE_STRING_POOL)
        writeU16(out, 2, 28)
        writeU32(out, 4, size)
        writeU32(out, 8, values.size)
        writeU32(out, 12, 0)
        writeU32(out, 16, 0)
        writeU32(out, 20, stringsStart)
        writeU32(out, 24, 0)
        var offset = 0
        for (i in encoded.indices) {
            writeU32(out, 28 + i * 4, offset)
            offset += encoded[i].size
        }
        var at = stringsStart
        for (chunk in encoded) {
            chunk.copyInto(out, at)
            at += chunk.size
        }
        return out
    }

    private fun encodeUtf16(value: String): ByteArray {
        val length = value.length
        val prefix = if (length > 0x7FFF) 4 else 2
        val out = ByteArray(prefix + length * 2 + 2)
        if (prefix == 4) {
            writeU16(out, 0, 0x8000 or (length ushr 16))
            writeU16(out, 2, length and 0xFFFF)
        } else {
            writeU16(out, 0, length)
        }
        for (i in 0 until length) writeU16(out, prefix + i * 2, value[i].code)
        return out
    }

    private fun u16(b: ByteArray, at: Int): Int =
        (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8)

    private fun u32(b: ByteArray, at: Int): Int =
        (b[at].toInt() and 0xFF) or
            ((b[at + 1].toInt() and 0xFF) shl 8) or
            ((b[at + 2].toInt() and 0xFF) shl 16) or
            ((b[at + 3].toInt() and 0xFF) shl 24)

    private fun writeU16(b: ByteArray, at: Int, v: Int) {
        b[at] = (v and 0xFF).toByte()
        b[at + 1] = ((v ushr 8) and 0xFF).toByte()
    }

    private fun writeU32(b: ByteArray, at: Int, v: Int) {
        b[at] = (v and 0xFF).toByte()
        b[at + 1] = ((v ushr 8) and 0xFF).toByte()
        b[at + 2] = ((v ushr 16) and 0xFF).toByte()
        b[at + 3] = ((v ushr 24) and 0xFF).toByte()
    }

    /** The registry of installed packages, kept in `apps.json` on the phone. */
    fun parseRegistry(text: String): Map<String, String> {
        val parsed = try {
            JsonParser.parseString(text)
        } catch (e: Exception) {
            // An unreadable registry is reported by the empty map; the caller
            // then refuses to claim a package instead of guessing.
            return emptyMap()
        }
        val root = parsed as? JsonObject ?: return emptyMap()
        return root.entrySet().mapNotNull { (k, v) ->
            v.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString?.let { k to it }
        }.toMap()
    }

    fun writeRegistry(registry: Map<String, String>): String {
        val root = JsonObject()
        registry.toSortedMap().forEach { (k, v) -> root.addProperty(k, v) }
        return root.toString()
    }
}
