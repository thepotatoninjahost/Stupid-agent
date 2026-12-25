package host.vorv.forge.res

import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import javax.xml.parsers.DocumentBuilderFactory

/**
 * The `android.R.attr` ids this compiler knows, named once.
 *
 * They are written as direct field references, not looked up by reflection:
 * every one is a compile-time constant, so the ids are present even in a unit
 * test whose `android.jar` is only a stub. An attribute that is not here is
 * refused by name instead of being written with a guessed id.
 */
internal object AndroidAttrs {

    val ids: Map<String, Int> = mapOf(
        "name" to android.R.attr.name,
        "label" to android.R.attr.label,
        "icon" to android.R.attr.icon,
        "theme" to android.R.attr.theme,
        "exported" to android.R.attr.exported,
        "allowBackup" to android.R.attr.allowBackup,
        "versionCode" to android.R.attr.versionCode,
        "versionName" to android.R.attr.versionName,
        "minSdkVersion" to android.R.attr.minSdkVersion,
        "targetSdkVersion" to android.R.attr.targetSdkVersion,
        "supportsRtl" to android.R.attr.supportsRtl,
        "hardwareAccelerated" to android.R.attr.hardwareAccelerated,
        "debuggable" to android.R.attr.debuggable,
        "orientation" to android.R.attr.orientation,
        "layout_width" to android.R.attr.layout_width,
        "layout_height" to android.R.attr.layout_height,
        "width" to android.R.attr.width,
        "height" to android.R.attr.height,
        "id" to android.R.attr.id,
        "text" to android.R.attr.text,
        "textSize" to android.R.attr.textSize,
        "textColor" to android.R.attr.textColor,
        "textStyle" to android.R.attr.textStyle,
        "hint" to android.R.attr.hint,
        "padding" to android.R.attr.padding,
        "paddingLeft" to android.R.attr.paddingLeft,
        "paddingRight" to android.R.attr.paddingRight,
        "paddingTop" to android.R.attr.paddingTop,
        "paddingBottom" to android.R.attr.paddingBottom,
        "background" to android.R.attr.background,
        "gravity" to android.R.attr.gravity,
        "layout_gravity" to android.R.attr.layout_gravity,
        "layout_weight" to android.R.attr.layout_weight,
        "layout_margin" to android.R.attr.layout_margin,
        "layout_marginTop" to android.R.attr.layout_marginTop,
        "layout_marginBottom" to android.R.attr.layout_marginBottom,
        "layout_marginStart" to android.R.attr.layout_marginStart,
        "layout_marginEnd" to android.R.attr.layout_marginEnd,
        "visibility" to android.R.attr.visibility,
        "inputType" to android.R.attr.inputType,
        "singleLine" to android.R.attr.singleLine,
        "maxLines" to android.R.attr.maxLines,
        "minLines" to android.R.attr.minLines,
        "ellipsize" to android.R.attr.ellipsize,
        "drawable" to android.R.attr.drawable,
        "color" to android.R.attr.color,
        "shape" to android.R.attr.shape,
        "fillColor" to android.R.attr.fillColor,
        "strokeColor" to android.R.attr.strokeColor,
        "strokeWidth" to android.R.attr.strokeWidth,
        "pathData" to android.R.attr.pathData,
        "viewportWidth" to android.R.attr.viewportWidth,
        "viewportHeight" to android.R.attr.viewportHeight,
        "src" to android.R.attr.src,
        "scaleType" to android.R.attr.scaleType,
        "contentDescription" to android.R.attr.contentDescription,
        "clickable" to android.R.attr.clickable,
        "alpha" to android.R.attr.alpha,
        // Theme items the generated values file writes.
        "colorPrimary" to android.R.attr.colorPrimary,
        "colorAccent" to android.R.attr.colorAccent,
        "windowBackground" to android.R.attr.windowBackground,
        "statusBarColor" to android.R.attr.statusBarColor,
        "navigationBarColor" to android.R.attr.navigationBarColor,
        "windowLightStatusBar" to android.R.attr.windowLightStatusBar,
        "textColorPrimary" to android.R.attr.textColorPrimary,
        "windowNoTitle" to android.R.attr.windowNoTitle,
        "windowActionBar" to android.R.attr.windowActionBar,
    )

    /** Parent themes the generated values file may use. */
    val styles: Map<String, Int> = mapOf(
        "android:Theme.Material.Light.NoActionBar" to android.R.style.Theme_Material_Light_NoActionBar,
        "android:Theme.Material.Light" to android.R.style.Theme_Material_Light,
        "android:Theme.Material.NoActionBar" to android.R.style.Theme_Material_NoActionBar,
    )

    val enums: Map<String, Map<String, Int>> = mapOf(
        "orientation" to mapOf("horizontal" to 0, "vertical" to 1),
        "gravity" to mapOf(
            "center" to 0x11, "center_horizontal" to 0x01, "center_vertical" to 0x10,
            "top" to 0x30, "bottom" to 0x50, "left" to 0x03, "right" to 0x05,
        ),
        "layout_gravity" to mapOf(
            "center" to 0x11, "center_horizontal" to 0x01, "center_vertical" to 0x10,
            "top" to 0x30, "bottom" to 0x50, "left" to 0x03, "right" to 0x05,
        ),
        "visibility" to mapOf("visible" to 0, "invisible" to 4, "gone" to 8),
        "inputType" to mapOf(
            "text" to 0x00000001, "textCapCharacters" to 0x00001001,
            "textCapWords" to 0x00002001, "textCapSentences" to 0x00004001,
            "textAutoCorrect" to 0x00008001, "textAutoComplete" to 0x00010001,
            "textMultiLine" to 0x00020001, "textImeMultiLine" to 0x00040001,
            "textNoSuggestions" to 0x00080001, "textUri" to 0x00000011,
            "textEmailAddress" to 0x00000021, "textEmailSubject" to 0x00000031,
            "textShortMessage" to 0x00000041, "textLongMessage" to 0x00000051,
            "textPersonName" to 0x00000061, "textPostalAddress" to 0x00000071,
            "textPassword" to 0x00000081, "textVisiblePassword" to 0x00000091,
            "textWebEditText" to 0x000000a1, "textFilter" to 0x000000b1,
            "textPhonetic" to 0x000000c1, "textWebEmailAddress" to 0x000000d1,
            "textWebPassword" to 0x000000e1,
            "number" to 0x00000002, "numberSigned" to 0x00001002,
            "numberDecimal" to 0x00002002, "numberPassword" to 0x00000012,
            "phone" to 0x00000003,
            "datetime" to 0x00000004, "date" to 0x00000014, "time" to 0x00000024,
        ),
        "textStyle" to mapOf("normal" to 0, "bold" to 1, "italic" to 2),
        "ellipsize" to mapOf("end" to 3, "start" to 2, "middle" to 1, "marquee" to 4),
        "scaleType" to mapOf("fitCenter" to 3, "centerCrop" to 5, "centerInside" to 4, "fitXY" to 6),
        "shape" to mapOf("rectangle" to 0, "oval" to 1, "line" to 2, "ring" to 3),
    )

    /** Integer names shared by every layout dimension. */
    val intNames: Map<String, Int> = mapOf(
        "match_parent" to -1, "fill_parent" to -1, "wrap_content" to -2,
    )

    val dimensionAttrs: Set<String> = setOf(
        "layout_width", "layout_height", "width", "height", "textSize", "padding",
        "paddingLeft", "paddingRight", "paddingTop", "paddingBottom", "layout_margin",
        "layout_marginTop", "layout_marginBottom", "layout_marginStart", "layout_marginEnd",
        "strokeWidth",
    )

    val floatAttrs: Set<String> = setOf("viewportWidth", "viewportHeight", "layout_weight", "alpha")

    val dimensionUnits: Map<String, Int> = mapOf(
        "px" to 0, "dp" to 1, "dip" to 1, "sp" to 2, "pt" to 3, "in" to 4, "mm" to 5,
    )
}

/**
 * Writes Android's binary XML: the resource table's compiled form of a layout,
 * a drawable, an adaptive icon or the manifest.
 *
 * The structure is the one `aapt2` writes, checked against its own output on
 * this machine: the chunk header, one UTF-8 string pool with every attribute
 * name first, the resource map that ties those names to `android.R.attr` ids,
 * then start/end namespace and element chunks with typed attribute values.
 */
internal class BinaryXml(
    /** Resolves `type/name` to a resource id; throws for a name that is absent. */
    private val resolve: (String) -> Int?,
    private val file: String,
) {

    fun compile(xml: String): ByteArray {
        val document = parse(xml)
        val pool = StringPool()
        val attrNames = mutableListOf<String>()
        val attrIds = mutableListOf<Int>()
        val seen = mutableSetOf<String>()

        fun collect(node: Node) {
            if (node is Element) {
                val attributes = node.attributes
                for (i in 0 until attributes.length) {
                    val attr = attributes.item(i)
                    val local = attr.localName ?: attr.nodeName.substringAfter(':')
                    if (attr.nodeName == "xmlns" || attr.nodeName.startsWith("xmlns:")) continue
                    val android = attr.namespaceURI == "http://schemas.android.com/apk/res/android"
                    if (!android && local != "package") {
                        throw ResCompiler.ResException(file, "attribute \"${attr.nodeName}\" is not in the android namespace")
                    }
                    if (seen.add(local)) {
                        attrNames += local
                        attrIds += if (android) {
                            AndroidAttrs.ids[local]
                                ?: throw ResCompiler.ResException(file, "unknown android attribute \"$local\"")
                        } else {
                            0
                        }
                    }
                }
                val children = node.childNodes
                for (i in 0 until children.length) collect(children.item(i))
            }
        }
        collect(document.documentElement)

        // Attribute names are the pool's first strings, in the same order as the
        // resource map entries. A name that is not an android attribute maps to 0.
        for (name in attrNames) pool.intern(name)

        val body = Chunks()
        body.startNamespace(pool.intern("android"), pool.intern("http://schemas.android.com/apk/res/android"))
        emit(document.documentElement, pool, body)
        body.endNamespace(pool.intern("android"), pool.intern("http://schemas.android.com/apk/res/android"))

        val out = Chunks()
        out.header()
        out.bytes(pool.write())
        out.resourceMap(attrIds)
        out.bytes(body.bytes())
        return out.finishXml()
    }

    private fun emit(element: Element, pool: StringPool, out: Chunks) {
        val attributes = element.attributes
        data class Attr(val ns: Int, val name: Int, val raw: Int, val type: Int, val data: Int, val order: Int)
        val encoded = mutableListOf<Attr>()
        for (i in 0 until attributes.length) {
            val attr = attributes.item(i)
            if (attr.nodeName == "xmlns" || attr.nodeName.startsWith("xmlns:")) continue
            val local = attr.localName ?: attr.nodeName.substringAfter(':')
            val android = attr.namespaceURI == "http://schemas.android.com/apk/res/android"
            if (!android && local != "package") {
                throw ResCompiler.ResException(file, "attribute \"${attr.nodeName}\" is not in the android namespace")
            }
            val raw = attr.nodeValue ?: ""
            val typed = when {
                !android -> Typed(0x03, pool.intern(raw))
                else -> encodeValue(local, raw, pool)
            }
            encoded += Attr(
                ns = if (android) pool.intern("http://schemas.android.com/apk/res/android") else -1,
                name = pool.intern(local),
                raw = if (typed.type == 0x03) typed.data else -1,
                type = typed.type,
                data = typed.data,
                order = if (android) (AndroidAttrs.ids[local] ?: Int.MAX_VALUE) else Int.MAX_VALUE,
            )
        }
        // aapt2 writes attributes in resource-id order; Android does not care,
        // but matching it keeps a diff against aapt2's output readable.
        val sorted = encoded.sortedBy { it.order }
        out.startElement(pool.intern(element.tagName), sorted.map { it.ns }, sorted.map { it.name }, sorted.map { it.raw }, sorted.map { it.type }, sorted.map { it.data })
        val children = element.childNodes
        for (i in 0 until children.length) {
            val child = children.item(i)
            if (child is Element) emit(child, pool, out)
        }
        out.endElement(pool.intern(element.tagName))
    }

    private data class Typed(val type: Int, val data: Int)

    private fun encodeValue(name: String, raw: String, pool: StringPool): Typed {
        val text = raw.trim()
        if (text.startsWith("@")) return Typed(0x01, reference(text))
        if (text.startsWith("?")) throw ResCompiler.ResException(file, "theme attribute references are not supported: $text")
        if (text.startsWith("#")) return Typed(0x1c, color(text))
        if (text == "true") return Typed(0x12, 0xFFFFFFFF.toInt())
        if (text == "false") return Typed(0x12, 0)
        AndroidAttrs.enums[name]?.let { values ->
            values[text]?.let { return Typed(0x10, it) }
            text.toIntOrNull()?.let { return Typed(0x10, it) }
            throw ResCompiler.ResException(
                file,
                "\"$text\" is not a value for android:$name; use one of ${values.keys.joinToString()}",
            )
        }
        AndroidAttrs.intNames[text]?.let { return Typed(0x10, it) }
        dimension(text)?.let { if (name in AndroidAttrs.dimensionAttrs || text.matches(DIMENSION)) return Typed(0x05, it) }
        text.toIntOrNull()?.let { return Typed(0x10, it) }
        if (name in AndroidAttrs.floatAttrs) {
            val f = text.toFloatOrNull() ?: throw ResCompiler.ResException(file, "\"$text\" is not a number for $name")
            return Typed(0x04, java.lang.Float.floatToIntBits(f))
        }
        return Typed(0x03, pool.intern(raw))
    }

    private fun reference(text: String): Int {
        if (text == "@null") return 0
        val body = text.removePrefix("@")
        if (body.startsWith("+id/")) {
            val name = body.removePrefix("+id/")
            return resolve("id/$name") ?: throw ResCompiler.ResException(file, "no id/$name was declared")
        }
        val type = body.substringBefore('/', "")
        val name = body.substringAfter('/', "")
        if (type.isEmpty() || name.isEmpty()) throw ResCompiler.ResException(file, "\"$text\" is not a resource reference")
        if (type == "android") {
            AndroidAttrs.styles[body.removePrefix("android:style/")]?.let { return it }
            throw ResCompiler.ResException(file, "this compiler does not resolve @android/$name; use the app's own resource")
        }
        return resolve("$type/$name") ?: throw ResCompiler.ResException(file, "no resource $type/$name exists")
    }

    private fun color(text: String): Int {
        val hex = text.removePrefix("#")
        val argb = when (hex.length) {
            3 -> "FF" + hex.map { "$it$it" }.joinToString("")
            4 -> hex.map { "$it$it" }.joinToString("")
            6 -> "FF$hex"
            8 -> hex
            else -> throw ResCompiler.ResException(file, "\"$text\" is not a color")
        }
        return argb.toLongOrNull(16)?.toInt()
            ?: throw ResCompiler.ResException(file, "\"$text\" is not a color")
    }

    /** `16dp` → the complex form Android stores: value × 256, then the unit. */
    private fun dimension(text: String): Int? {
        val match = DIMENSION.matchEntire(text) ?: return null
        val value = match.groupValues[1].toFloatOrNull() ?: return null
        val unit = AndroidAttrs.dimensionUnits[match.groupValues[2]] ?: return null
        return (Math.round(value * 256f) shl 0) or unit
    }

    private fun parse(xml: String): org.w3c.dom.Document {
        if (xml.contains("<!DOCTYPE", ignoreCase = true)) {
            throw ResCompiler.ResException(file, "document type declarations are not allowed")
        }
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            isExpandEntityReferences = false
        }
        try {
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        } catch (_: Exception) {
            // Older platforms reject the feature; the DOCTYPE check above still holds.
        }
        return try {
            factory.newDocumentBuilder().parse(ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8)))
        } catch (e: Exception) {
            throw ResCompiler.ResException(file, "not valid XML: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    companion object {
        private val DIMENSION = Regex("""^(-?\d+(?:\.\d+)?)(px|dp|dip|sp|pt|in|mm)$""")
    }
}

/** A UTF-8 string pool, the form `aapt2` writes for manifests and layouts. */
internal class StringPool {
    private val values = mutableListOf<String>()
    private val index = mutableMapOf<String, Int>()

    fun intern(value: String): Int = index.getOrPut(value) {
        values += value
        values.size - 1
    }

    fun write(): ByteArray {
        val encoded = values.map { encode(it) }
        val stringsStart = 28 + values.size * 4
        val dataSize = encoded.sumOf { it.size }
        val pad = (4 - dataSize % 4) % 4
        val out = ByteArray(stringsStart + dataSize + pad)
        put16(out, 0, 0x0001)
        put16(out, 2, 28)
        put32(out, 4, out.size)
        put32(out, 8, values.size)
        put32(out, 12, 0)
        put32(out, 16, 0x0100) // UTF-8
        put32(out, 20, stringsStart)
        put32(out, 24, 0)
        var offset = 0
        for (i in encoded.indices) {
            put32(out, 28 + i * 4, offset)
            offset += encoded[i].size
        }
        var at = stringsStart
        for (chunk in encoded) {
            chunk.copyInto(out, at)
            at += chunk.size
        }
        return out
    }

    private fun put16(b: ByteArray, at: Int, value: Int) {
        b[at] = (value and 0xFF).toByte()
        b[at + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    private fun put32(b: ByteArray, at: Int, value: Int) {
        b[at] = (value and 0xFF).toByte()
        b[at + 1] = ((value ushr 8) and 0xFF).toByte()
        b[at + 2] = ((value ushr 16) and 0xFF).toByte()
        b[at + 3] = ((value ushr 24) and 0xFF).toByte()
    }

    private fun encode(value: String): ByteArray {
        val bytes = value.toByteArray(Charsets.UTF_8)
        val chars = value.length
        val charLen = if (chars > 0x7F) byteArrayOf((0x80 or (chars shr 8)).toByte(), (chars and 0xFF).toByte())
        else byteArrayOf(chars.toByte())
        val byteLen = if (bytes.size > 0x7F) byteArrayOf((0x80 or (bytes.size shr 8)).toByte(), (bytes.size and 0xFF).toByte())
        else byteArrayOf(bytes.size.toByte())
        return charLen + byteLen + bytes + byteArrayOf(0)
    }
}

/** Little-endian chunk writer with the chunk shapes Android's parser expects. */
internal class Chunks(internal val sink: java.io.ByteArrayOutputStream = java.io.ByteArrayOutputStream()) {

    fun bytes(): ByteArray = sink.toByteArray()

    fun header() {
        u16(0x0003)
        u16(8)
        u32(0)
    }

    fun finishXml(): ByteArray {
        val out = sink.toByteArray()
        writeU32(out, 4, out.size)
        return out
    }

    fun bytes(data: ByteArray) {
        sink.write(data, 0, data.size)
    }

    fun startNamespace(prefix: Int, uri: Int) {
        u16(0x0100)
        u16(16)
        u32(24)
        u32(1) // line number
        u32(0xFFFFFFFF.toInt())
        u32(prefix)
        u32(uri)
    }

    fun endNamespace(prefix: Int, uri: Int) {
        u16(0x0101)
        u16(16)
        u32(24)
        u32(1)
        u32(0xFFFFFFFF.toInt())
        u32(prefix)
        u32(uri)
    }

    fun startElement(
        name: Int,
        ns: List<Int>,
        attrNames: List<Int>,
        raws: List<Int>,
        types: List<Int>,
        data: List<Int>,
    ) {
        val count = attrNames.size
        u16(0x0102)
        u16(16)
        u32(16 + 20 + count * 20)
        u32(1) // line number
        u32(0xFFFFFFFF.toInt()) // comment
        u32(0xFFFFFFFF.toInt()) // the element's own namespace: none
        u32(name)
        u16(20) // attributeStart
        u16(20) // attributeSize
        u16(count)
        u16(0) // idIndex
        u16(0) // classIndex
        u16(0) // styleIndex
        for (i in 0 until count) {
            u32(ns[i])
            u32(attrNames[i])
            u32(raws[i])
            u16(8) // Res_value size
            sink.write(0) // res0
            sink.write(types[i])
            u32(data[i])
        }
    }

    fun endElement(name: Int) {
        u16(0x0103)
        u16(16)
        u32(24)
        u32(1)
        u32(0xFFFFFFFF.toInt())
        u32(0xFFFFFFFF.toInt()) // the element's own namespace: none
        u32(name)
    }

    /** The resource map chunk: one attr id for each attribute-name string. */
    fun resourceMap(ids: List<Int>) {
        u16(0x0180)
        u16(8)
        u32(8 + ids.size * 4)
        for (id in ids) u32(id)
    }

    internal fun u16(value: Int) {
        sink.write(value and 0xFF)
        sink.write((value ushr 8) and 0xFF)
    }

    internal fun u32(value: Int) {
        sink.write(value and 0xFF)
        sink.write((value ushr 8) and 0xFF)
        sink.write((value ushr 16) and 0xFF)
        sink.write((value ushr 24) and 0xFF)
    }

    internal fun writeU32(b: ByteArray, at: Int, v: Int) {
        b[at] = (v and 0xFF).toByte()
        b[at + 1] = ((v ushr 8) and 0xFF).toByte()
        b[at + 2] = ((v ushr 16) and 0xFF).toByte()
        b[at + 3] = ((v ushr 24) and 0xFF).toByte()
    }
}
