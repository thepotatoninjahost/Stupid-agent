package host.vorv.forge.res

import java.io.ByteArrayOutputStream

/**
 * Writes `resources.arsc`, the table Android reads to resolve every id.
 *
 * The layout is the documented one and `aapt2`'s own: a table header, one
 * global string pool of values, then a package chunk holding the type-name
 * pool, the key-name pool, and for every type a spec chunk and one chunk per
 * configuration. References are plain ids; styles are complex entries whose
 * items point at android attribute ids.
 */
internal class ResTableWriter(private val packageName: String) {

    sealed interface Value {
        /** A string value, or a path to an APK file for a layout/drawable. */
        data class Text(val text: String) : Value
        data class Color(val argb: Int) : Value
        /** Already in Android's complex dimension form. */
        data class Dimension(val data: Int) : Value
        data class Reference(val id: Int) : Value
        /** `@+id` entry: a boolean false, as aapt2 writes it. */
        data object Id : Value
        data class Style(val parent: Int, val items: List<Pair<Int, Value>>) : Value
        data class Bool(val value: Boolean) : Value
        data class Number(val value: Int) : Value
        data class Float(val bits: Int) : Value
    }

    data class Config(val density: Int? = null, val sdk: Int? = null) {
        val isBase: Boolean get() = density == null && sdk == null
    }

    data class Entry(val type: String, val name: String, val config: Config, val value: Value)

    data class TypeName(val name: String, val id: Int)

    fun build(types: List<TypeName>, entries: List<Entry>): ByteArray {
        val byType = entries.groupBy { it.type }
        val typeNames = types.sortedBy { it.id }

        // The global pool holds every string value; the entry's data is its index.
        val global = LinkedHashMap<String, Int>()
        fun intern(text: String): Int = global.getOrPut(text) { global.size }

        // Key pool: every entry name, once, sorted.
        val keys = entries.map { it.name }.distinct().sorted()
        val keyIndex = keys.withIndex().associate { it.value to it.index }

        val chunks = ByteArrayOutputStream()
        for (type in typeNames) {
            val list = byType[type.name].orEmpty()
            if (list.isEmpty()) continue
            val names = list.map { it.name }.distinct().sorted()
            val index = names.withIndex().associate { it.value to it.index }
            chunks.write(typeSpec(type.id, names.size).bytes())
            val byConfig = list.groupBy { it.config }
            for ((config, group) in byConfig.entries.sortedBy { it.key.hashCode() }) {
                chunks.write(typeChunk(type.id, names, index, config, group, keyIndex, ::intern).bytes())
            }
        }

        val typeStrings = typePool(typeNames)
        val keyStrings = keyPool(keys)
        val packageBody = ByteArrayOutputStream()
        packageBody.write(typeStrings)
        packageBody.write(keyStrings)
        packageBody.write(chunks.toByteArray())
        val packageChunk = packageChunk(
            body = packageBody.toByteArray(),
            keyStringsOffset = 288 + typeStrings.size,
            typeCount = typeNames.size,
            keyCount = keys.size,
        )

        val out = ByteArrayOutputStream()
        val globalPool = stringPool(global.keys.toList(), utf8 = true)
        out.write(tableHeader(12 + globalPool.size + packageChunk.size).bytes())
        out.write(globalPool)
        out.write(packageChunk)
        return out.toByteArray()
    }

    private fun typeSpec(id: Int, count: Int): Chunks = Chunks().apply {
        u16(0x0202)
        u16(16)
        u32(16 + count * 4)
        sink.write(id)
        sink.write(0)
        u16(0)
        u32(count)
        repeat(count) { u32(0) }
    }

    private fun typeChunk(
        id: Int,
        names: List<String>,
        index: Map<String, Int>,
        config: Config,
        entries: List<Entry>,
        keyIndex: Map<String, Int>,
        intern: (String) -> Int,
    ): Chunks {
        val configBytes = config(config)
        val header = 20 + configBytes.size
        val offsets = IntArray(names.size) { -1 }
        val data = ByteArrayOutputStream()
        for (entry in entries) {
            val at = index[entry.name] ?: continue
            // Entry offsets are relative to entriesStart, not to the chunk.
            offsets[at] = data.size()
            data.write(entry(entry, keyIndex, intern))
        }
        val entryCount = names.size
        val entriesStart = header + entryCount * 4
        return Chunks().apply {
            u16(0x0201)
            u16(header)
            u32(entriesStart + data.size())
            sink.write(id)
            sink.write(0) // flags: no sparse, no offset16
            u16(0)
            u32(entryCount)
            u32(entriesStart)
            bytes(configBytes)
            for (offset in offsets) u32(offset)
            bytes(data.toByteArray())
        }
    }

    private fun entry(entry: Entry, keyIndex: Map<String, Int>, intern: (String) -> Int): ByteArray {
        val key = keyIndex[entry.name] ?: error("key ${entry.name} has no index")
        val value = entry.value
        return if (value is Value.Style) {
            val out = Chunks()
            out.u16(16) // entry size
            out.u16(1) // complex
            out.u32(key)
            out.u32(value.parent)
            out.u32(value.items.size)
            for ((attrId, item) in value.items) {
                out.u32(attrId)
                out.value(item, intern)
            }
            out.bytes()
        } else {
            val out = Chunks()
            out.u16(8)
            out.u16(0)
            out.u32(key)
            out.value(value, intern)
            out.bytes()
        }
    }

    private fun Chunks.value(value: Value, intern: (String) -> Int) {
        u16(8)
        sink.write(0)
        when (value) {
            is Value.Text -> {
                sink.write(0x03)
                u32(intern(value.text))
            }
            is Value.Color -> {
                sink.write(0x1c)
                u32(value.argb)
            }
            is Value.Dimension -> {
                sink.write(0x05)
                u32(value.data)
            }
            is Value.Reference -> {
                sink.write(0x01)
                u32(value.id)
            }
            is Value.Id -> {
                sink.write(0x12)
                u32(0)
            }
            is Value.Bool -> {
                sink.write(0x12)
                u32(if (value.value) 0xFFFFFFFF.toInt() else 0)
            }
            is Value.Number -> {
                sink.write(0x10)
                u32(value.value)
            }
            is Value.Float -> {
                sink.write(0x04)
                u32(value.bits)
            }
            is Value.Style -> error("a style cannot be a plain value")
        }
    }

    /** ResTable_config, 64 bytes: density at 14, sdkVersion at 24. */
    private fun config(config: Config): ByteArray {
        val out = ByteArray(64)
        write(out, 0, 64)
        if (config.density != null) write(out, 14, config.density)
        if (config.sdk != null) write(out, 24, config.sdk)
        return out
    }

    private fun tableHeader(size: Int): Chunks = Chunks().apply {
        u16(0x0002)
        u16(12)
        u32(size)
        u32(1)
    }

    /** The package header: id, 128 UTF-16 name chars, the two pool offsets. */
    private fun packageChunk(body: ByteArray, keyStringsOffset: Int, typeCount: Int, keyCount: Int): ByteArray {
        val header = ByteArray(288)
        write32(header, 0, 0x0200)
        write16(header, 2, 288)
        write32(header, 4, 288 + body.size)
        write32(header, 8, 0x7f)
        val name = packageName.toCharArray()
        for (i in 0 until minOf(name.size, 127)) write16(header, 12 + i * 2, name[i].code)
        write32(header, 268, 288) // typeStrings, right after the header
        write32(header, 272, typeCount) // lastPublicType
        write32(header, 276, keyStringsOffset)
        write32(header, 280, keyCount) // lastPublicKey
        write32(header, 284, 0) // typeIdOffset
        return header + body
    }

    private fun typePool(types: List<TypeName>): ByteArray {
        // UTF-16, as aapt2 writes the type pool (no UTF-8 flag).
        return stringPool(types.sortedBy { it.id }.map { it.name }, utf8 = false)
    }

    private fun keyPool(keys: List<String>): ByteArray = stringPool(keys, utf8 = true)

    private fun stringPool(values: List<String>, utf8: Boolean): ByteArray {
        val encoded = values.map { if (utf8) encodeUtf8(it) else encodeUtf16(it) }
        val count = values.size
        val offsetsSize = 4 * count
        var dataSize = 0
        for (chunk in encoded) dataSize += chunk.size
        val pad = (4 - dataSize % 4) % 4
        val stringsStart = 28 + offsetsSize
        val out = ByteArray(stringsStart + dataSize + pad)
        write16(out, 0, 0x0001)
        write16(out, 2, 28)
        write32(out, 4, out.size)
        write32(out, 8, count)
        write32(out, 12, 0)
        write32(out, 16, if (utf8) 0x0100 else 0)
        write32(out, 20, stringsStart)
        write32(out, 24, 0)
        var offset = 0
        for (i in encoded.indices) {
            write32(out, 28 + i * 4, offset)
            offset += encoded[i].size
        }
        var at = stringsStart
        for (chunk in encoded) {
            chunk.copyInto(out, at)
            at += chunk.size
        }
        return out
    }

    private fun encodeUtf8(value: String): ByteArray {
        val data = value.toByteArray(Charsets.UTF_8)
        val chars = value.length
        val charPart = if (chars > 0x7F) byteArrayOf((0x80 or (chars shr 8)).toByte(), (chars and 0xFF).toByte())
        else byteArrayOf(chars.toByte())
        val bytePart = if (data.size > 0x7F) byteArrayOf((0x80 or (data.size shr 8)).toByte(), (data.size and 0xFF).toByte())
        else byteArrayOf(data.size.toByte())
        return charPart + bytePart + data + byteArrayOf(0)
    }

    private fun encodeUtf16(value: String): ByteArray {
        val out = ByteArray(2 + value.length * 2 + 2)
        write16(out, 0, value.length)
        for (i in value.indices) write16(out, 2 + i * 2, value[i].code)
        return out
    }

    private fun write(b: ByteArray, at: Int, value: Int) {
        b[at] = (value and 0xFF).toByte()
        b[at + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    private fun write16(b: ByteArray, at: Int, value: Int) {
        b[at] = (value and 0xFF).toByte()
        b[at + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    private fun write32(b: ByteArray, at: Int, value: Int) {
        b[at] = (value and 0xFF).toByte()
        b[at + 1] = ((value ushr 8) and 0xFF).toByte()
        b[at + 2] = ((value ushr 16) and 0xFF).toByte()
        b[at + 3] = ((value ushr 24) and 0xFF).toByte()
    }
}
