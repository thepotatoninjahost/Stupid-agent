package host.vorv.forge.res

import org.w3c.dom.Document
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Turns a project's `res/` tree and its text `AndroidManifest.xml` into the
 * binary form Android installs.
 *
 * The phone carries no `aapt2`: it is a native program and the payload ships
 * only Java runtimes and jars. So the same bytes `aapt2` produces are written
 * here: one string pool, one resource table with a package, a type spec and a
 * type chunk for every resource type, and binary XML for the manifest and every
 * layout, drawable and adaptive icon. The tests check the result with the real
 * `aapt2` on this machine.
 */
class ResCompiler(
    private val packageName: String,
    private val label: String,
) {

    /** Everything the builder needs after a compile. */
    data class Compiled(
        /** `resources.arsc`, ready to be stored in the APK. */
        val arsc: ByteArray,
        /** Compiled res files, path inside the APK → bytes. */
        val resFiles: Map<String, ByteArray>,
        /** Compiled `AndroidManifest.xml`. */
        val manifest: ByteArray,
        /** The generated `R` class, Kotlin. */
        val rClass: String,
        /** The generated `R` class, Java. */
        val rClassJava: String,
        /** Resource id for every `type/name`, e.g. `layout/activity_home`. */
        val ids: Map<String, Int>,
        /** Every activity the manifest declares, by class name. */
        val activities: List<String>,
    )

    /** A failure the owner can act on: which file, and what is wrong with it. */
    class ResException(val file: String, val reason: String) :
        Exception("$file: $reason")

    fun compile(resDir: File?, manifestXml: String): Compiled {
        val declarations = mutableListOf<Decl>()
        val xmlResources = mutableMapOf<String, String>() // apk path → text
        val rawResources = mutableMapOf<String, ByteArray>() // apk path → bytes

        if (resDir != null && resDir.isDirectory) {
            val folders = resDir.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name }.orEmpty()
            for (folder in folders) {
                if (folder.name == "values") {
                    folder.listFiles()?.filter { it.isFile && it.name.endsWith(".xml") }
                        ?.sortedBy { it.name }
                        ?.forEach { parseValues(it, declarations) }
                    continue
                }
                val spec = resourceFolder(folder.name) ?: throw ResException(folder.name, "this folder is not a resource type this compiler writes")
                for (file in folder.listFiles()?.filter { it.isFile }?.sortedBy { it.name }.orEmpty()) {
                    val extension = file.extension.lowercase()
                    val apkPath = "res/${folder.name}/${file.name}"
                    val name = file.nameWithoutExtension
                    if (!NAME.matches(name)) {
                        throw ResException(apkPath, "a resource name must be lower-case letters, digits and _")
                    }
                    declarations += Decl(spec.type, name, spec.config, Raw.FileResource(apkPath))
                    if (extension == "xml") {
                        xmlResources[apkPath] = try {
                            file.readText()
                        } catch (e: Exception) {
                            throw ResException(apkPath, "could not read it: ${e.message}")
                        }
                    } else {
                        rawResources[apkPath] = file.readBytes()
                    }
                }
            }
        }

        // Every @+id/name in a layout is an id resource the code can bind.
        // The same id can appear in several screens; it is still one resource.
        val declaredIds = mutableSetOf<String>()
        for (text in xmlResources.values) {
            for (match in ID_DECL.findAll(text)) {
                if (declaredIds.add(match.groupValues[1])) {
                    declarations += Decl("id", match.groupValues[1], ResTableWriter.Config(), Raw.Id)
                }
            }
        }

        val ids = allocate(declarations)
        val writerEntries = declarations.map { decl ->
            ResTableWriter.Entry(decl.type, decl.name, decl.config, resolve(decl.raw, ids, decl.name))
        }
        val arsc = ResTableWriter(packageName).build(types(), writerEntries)

        val resolver: (String) -> Int? = { key -> ids[key] }
        val compiledFiles = mutableMapOf<String, ByteArray>()
        for ((path, text) in xmlResources) {
            compiledFiles[path] = BinaryXml(resolver, path).compile(text)
        }
        compiledFiles.putAll(rawResources)

        val manifestDocument = parseXml(manifestXml, "AndroidManifest.xml")
        val root = manifestDocument.documentElement
        if (root.tagName != "manifest") throw ResException("AndroidManifest.xml", "the root element must be <manifest>")
        val declaredPackage = root.getAttribute("package")
        if (declaredPackage != packageName) {
            throw ResException(
                "AndroidManifest.xml",
                "package is \"$declaredPackage\" but the app's id is \"$packageName\"",
            )
        }
        val activities = mutableListOf<String>()
        forEachElement(root) { element ->
            if (element.tagName == "activity") {
                val name = element.getAttributeNS(ANDROID_NS, "name")
                if (name.isNotBlank()) activities += name
            }
        }
        val manifest = BinaryXml(resolver, "AndroidManifest.xml").compile(manifestXml)

        return Compiled(
            arsc = arsc,
            resFiles = compiledFiles,
            manifest = manifest,
            rClass = rClass(ids, kotlin = true),
            rClassJava = rClass(ids, kotlin = false),
            ids = ids,
            activities = activities.distinct(),
        )
    }

    // ---- the declaration model ------------------------------------------------

    private data class Decl(
        val type: String,
        val name: String,
        val config: ResTableWriter.Config,
        val raw: Raw,
    )

    private sealed interface Raw {
        data class Text(val text: String) : Raw
        data class Color(val argb: Int) : Raw
        data class ColorRef(val name: String) : Raw
        data class Dimension(val data: Int) : Raw
        data class DimensionRef(val name: String) : Raw
        data class Reference(val key: String) : Raw
        data class Style(val parent: String, val items: List<Pair<Int, Raw>>) : Raw
        data object Id : Raw
        data class Bool(val value: Boolean) : Raw
        data class Number(val value: Int) : Raw
        data class FloatValue(val bits: Int) : Raw
        data class FileResource(val path: String) : Raw
    }

    private fun resolve(raw: Raw, ids: Map<String, Int>, name: String): ResTableWriter.Value = when (raw) {
        is Raw.Text -> ResTableWriter.Value.Text(raw.text)
        is Raw.Color -> ResTableWriter.Value.Color(raw.argb)
        is Raw.ColorRef -> ResTableWriter.Value.Reference(ref(raw.name, ids, name))
        is Raw.Dimension -> ResTableWriter.Value.Dimension(raw.data)
        is Raw.DimensionRef -> ResTableWriter.Value.Reference(ref(raw.name, ids, name))
        is Raw.Reference -> ResTableWriter.Value.Reference(ref(raw.key, ids, name))
        is Raw.Id -> ResTableWriter.Value.Id
        is Raw.Bool -> ResTableWriter.Value.Bool(raw.value)
        is Raw.Number -> ResTableWriter.Value.Number(raw.value)
        is Raw.FloatValue -> ResTableWriter.Value.Float(raw.bits)
        is Raw.FileResource -> ResTableWriter.Value.Text(raw.path)
        is Raw.Style -> ResTableWriter.Value.Style(
            parent = when {
                raw.parent.isBlank() -> 0
                raw.parent.startsWith("android:") -> AndroidAttrs.styles[raw.parent]
                    ?: throw ResException("res/values", "style $name has an unknown parent \"${raw.parent}\"")
                else -> ref(raw.parent.removePrefix("@"), ids, name)
            },
            items = raw.items.map { (attr, item) -> attr to resolve(item, ids, name) },
        )
    }

    private fun ref(key: String, ids: Map<String, Int>, owner: String): Int =
        ids[key] ?: throw ResException("res/values", "\"$owner\" refers to $key, which does not exist")

    private data class FolderSpec(val type: String, val config: ResTableWriter.Config)

    private fun resourceFolder(name: String): FolderSpec? {
        val parts = name.split('-')
        val type = when (parts.first()) {
            "layout", "drawable", "mipmap" -> parts.first()
            else -> return null
        }
        var density: Int? = null
        var sdk: Int? = null
        for (part in parts.drop(1)) {
            DENSITIES[part]?.let { density = it }
            if (part.startsWith("v") && part.drop(1).toIntOrNull() != null) sdk = part.drop(1).toInt()
        }
        return FolderSpec(type, ResTableWriter.Config(density = density, sdk = sdk))
    }

    // ---- values ---------------------------------------------------------------

    private fun parseValues(file: File, into: MutableList<Decl>) {
        val document = parseXml(file.readText(), file.name)
        val root = document.documentElement
        if (root.tagName != "resources") throw ResException(file.name, "the root element must be <resources>")
        for (child in childElements(root)) {
            val name = child.getAttribute("name")
            val nameOk = if (child.tagName == "style") STYLE_NAME.matches(name) else NAME.matches(name)
            if (!nameOk) throw ResException(file.name, "<${child.tagName}> has no usable name \"$name\"")
            val raw: Raw = when (child.tagName) {
                "string" -> Raw.Text(child.textContent)
                "color" -> colorValue(child.textContent.trim(), child, file)
                "dimen" -> dimensionValue(child.textContent.trim(), child, file)
                "bool" -> Raw.Bool(child.textContent.trim() == "true")
                "integer" -> Raw.Number(child.textContent.trim().toIntOrNull() ?: 0)
                "item" -> {
                    if (child.getAttribute("type") != "id") {
                        throw ResException(file.name, "<item> for ${child.getAttribute("type")} is not supported")
                    }
                    Raw.Id
                }
                "style" -> {
                    val parent = child.getAttribute("parent")
                    if (parent.isNotBlank() && !parent.startsWith("android:") && !parent.startsWith("@style/")) {
                        throw ResException(file.name, "style $name has parent \"$parent\"; use android: or @style/")
                    }
                    val items = mutableListOf<Pair<Int, Raw>>()
                    for (item in childElements(child)) {
                        if (item.tagName != "item") throw ResException(file.name, "style $name holds <${item.tagName}>")
                        val attr = item.getAttribute("name")
                        if (!attr.startsWith("android:")) {
                            throw ResException(file.name, "style $name has item \"$attr\"; only android: attributes are supported")
                        }
                        val attrId = AndroidAttrs.ids[attr.removePrefix("android:")]
                            ?: throw ResException(file.name, "style $name has item \"$attr\", which this compiler does not know")
                        items += attrId to attributeValue(item.textContent.trim(), item, file)
                    }
                    Raw.Style(parent, items)
                }
                else -> throw ResException(file.name, "<${child.tagName}> is not supported")
            }
            into += Decl(child.tagName.let { if (it == "item") "id" else it }, name, ResTableWriter.Config(), raw)
        }
    }

    private fun colorValue(text: String, element: Element, file: File): Raw {
        if (text.startsWith("@")) return Raw.ColorRef(text.removePrefix("@"))
        val hex = text.removePrefix("#")
        val argb = when (hex.length) {
            3 -> "FF" + hex.map { "$it$it" }.joinToString("")
            4 -> hex.map { "$it$it" }.joinToString("")
            6 -> "FF$hex"
            8 -> hex
            else -> throw ResException(file.name, "color ${element.getAttribute("name")} is not a color: \"$text\"")
        }
        return Raw.Color(argb.toLongOrNull(16)?.toInt() ?: throw ResException(file.name, "\"$text\" is not a color"))
    }

    private fun dimensionValue(text: String, element: Element, file: File): Raw {
        if (text.startsWith("@")) return Raw.DimensionRef(text.removePrefix("@"))
        val match = DIMENSION.matchEntire(text)
            ?: throw ResException(file.name, "dimen ${element.getAttribute("name")} is not a dimension: \"$text\"")
        val value = match.groupValues[1].toFloat()
        val unit = AndroidAttrs.dimensionUnits[match.groupValues[2]]
            ?: throw ResException(file.name, "\"$text\" has no supported unit")
        return Raw.Dimension((Math.round(value * 256f)) or unit)
    }

    private fun attributeValue(text: String, element: Element, file: File): Raw {
        if (text.startsWith("@")) return Raw.Reference(text.removePrefix("@"))
        if (text.startsWith("#")) return colorValue(text, element, file)
        DIMENSION.matchEntire(text)?.let { return dimensionValue(text, element, file) }
        text.toIntOrNull()?.let { return Raw.Number(it) }
        if (text == "true" || text == "false") return Raw.Bool(text == "true")
        return Raw.Text(text)
    }

    // ---- ids ------------------------------------------------------------------

    /** Type ids in the same alphabetical order aapt2 uses, ids starting at 1. */
    private fun types(): List<ResTableWriter.TypeName> = TYPE_ORDER.mapIndexed { i, name ->
        ResTableWriter.TypeName(name, i + 1)
    }

    private fun allocate(declarations: List<Decl>): Map<String, Int> {
        val seen = mutableSetOf<String>()
        for (decl in declarations) {
            val key = "${decl.type}/${decl.name}@${decl.config.density}/${decl.config.sdk}"
            if (!seen.add(key)) {
                throw ResException("res/", "resource ${decl.type}/${decl.name} is defined twice")
            }
        }
        val ids = mutableMapOf<String, Int>()
        for (type in TYPE_ORDER) {
            val names = declarations.filter { it.type == type }.map { it.name }.distinct().sorted()
            val typeId = TYPE_ORDER.indexOf(type) + 1
            for ((index, name) in names.withIndex()) {
                ids["$type/$name"] = 0x7f000000 or (typeId shl 16) or index
            }
        }
        return ids
    }

    // ---- R class --------------------------------------------------------------

    private fun rClass(ids: Map<String, Int>, kotlin: Boolean): String = buildString {
        if (kotlin) {
            appendLine("package host.vorv.app")
            appendLine()
            appendLine("object R {")
            for (type in TYPE_ORDER) {
                val names = ids.keys.filter { it.startsWith("$type/") }.map { it.substringAfter('/') }.sorted()
                if (names.isEmpty()) continue
                appendLine("    object $type {")
                for (name in names) appendLine("        const val $name = 0x${ids.getValue("$type/$name").toString(16)}")
                appendLine("    }")
            }
            appendLine("}")
        } else {
            appendLine("package host.vorv.app;")
            appendLine()
            appendLine("public final class R {")
            for (type in TYPE_ORDER) {
                val names = ids.keys.filter { it.startsWith("$type/") }.map { it.substringAfter('/') }.sorted()
                if (names.isEmpty()) continue
                appendLine("    public static final class $type {")
                for (name in names) {
                    appendLine("        public static final int $name = 0x${ids.getValue("$type/$name").toString(16)};")
                }
                appendLine("    }")
            }
            appendLine("}")
        }
    }

    // ---- XML ------------------------------------------------------------------

    private fun parseXml(text: String, file: String): Document {
        if (text.contains("<!DOCTYPE", ignoreCase = true)) throw ResException(file, "document type declarations are not allowed")
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            isExpandEntityReferences = false
        }
        try {
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        } catch (_: Exception) {
            // The DOCTYPE test above still stands on older parsers.
        }
        return try {
            factory.newDocumentBuilder().parse(ByteArrayInputStream(text.toByteArray(Charsets.UTF_8)))
        } catch (e: Exception) {
            throw ResException(file, "not valid XML: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun childElements(parent: Element): List<Element> {
        val out = mutableListOf<Element>()
        val nodes = parent.childNodes
        for (i in 0 until nodes.length) (nodes.item(i) as? Element)?.let { out += it }
        return out
    }

    private fun forEachElement(root: Element, action: (Element) -> Unit) {
        action(root)
        for (child in childElements(root)) forEachElement(child, action)
    }

    companion object {
        private const val ANDROID_NS = "http://schemas.android.com/apk/res/android"

        /** The type order, and so the type id, of every resource this compiler writes. */
        private val TYPE_ORDER = listOf("color", "dimen", "drawable", "id", "layout", "mipmap", "string", "style")

        private val NAME = Regex("""^[a-z][a-z0-9_]{0,40}$""")
        private val STYLE_NAME = Regex("""^[A-Za-z][A-Za-z0-9_]{0,40}$""")
        private val ID_DECL = Regex("""@\+id/([A-Za-z_][A-Za-z0-9_]*)""")
        private val DIMENSION = Regex("""^(-?\d+(?:\.\d+)?)(px|dp|dip|sp|pt|in|mm)$""")

        private val DENSITIES = mapOf(
            "ldpi" to 120, "mdpi" to 160, "tvdpi" to 213, "hdpi" to 240,
            "xhdpi" to 320, "xxhdpi" to 480, "xxxhdpi" to 640,
            "nodpi" to 0xFFFF, "anydpi" to 0xFFFE,
        )

    }
}
