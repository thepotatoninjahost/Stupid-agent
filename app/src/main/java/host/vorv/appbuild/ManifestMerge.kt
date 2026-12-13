package host.vorv.appbuild

import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import java.io.StringWriter
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult

/**
 * Merges the model's manifest fragment into the manifest app code wrote.
 *
 * Slice 2 lets the model add activities, so a reply can carry a fragment such
 * as `<manifest><application><activity android:name=".InfoActivity"/></application></manifest>`.
 * Nothing else may pass: no permissions, no providers, no `uses-sdk` rewrite,
 * no package change, and no component name outside `host.vorv.app`. The
 * launcher and the screens app code wrote are never touched.
 */
object ManifestMerge {

    private const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
    private val ACTIVITY_ATTRS = setOf("name", "exported", "label", "theme")

    data class Merged(val text: String, val activities: List<String>)

    sealed interface Result {
        data class Ok(val merged: Merged) : Result
        data class Bad(val reason: String) : Result
    }

    fun merge(base: String, extra: String, packagePrefix: String): Result {
        val baseDoc = try {
            parse(base)
        } catch (e: Exception) {
            return Result.Bad("the generated manifest is not valid XML: ${e.message}")
        }
        val extraDoc = try {
            parse(extra)
        } catch (e: Exception) {
            return Result.Bad("the manifest edit is not valid XML: ${e.message ?: e.javaClass.simpleName}")
        }

        val extraRoot = extraDoc.documentElement
            ?: return Result.Bad("the manifest edit has no root element")
        if (extraRoot.tagName != "manifest") {
            return Result.Bad("the manifest edit must start with <manifest>, not <${extraRoot.tagName}>")
        }
        val fragments = mutableListOf<Element>()
        for (child in elements(extraRoot)) {
            if (child.tagName != "application") {
                return Result.Bad("the manifest edit may only add activities; <${child.tagName}> is not allowed")
            }
            for (activity in elements(child)) {
                if (activity.tagName != "activity") {
                    return Result.Bad("the manifest edit may only add activities; <${activity.tagName}> is not allowed")
                }
                val attributes = activity.attributes
                for (i in 0 until attributes.length) {
                    val attr = attributes.item(i)
                    if (attr.nodeName.startsWith("xmlns")) continue
                    val local = attr.localName ?: attr.nodeName.substringAfter(':')
                    if (attr.namespaceURI != ANDROID_NS || local !in ACTIVITY_ATTRS) {
                        return Result.Bad("activity \"${activity.getAttributeNS(ANDROID_NS, "name")}\" has an attribute this merge does not allow: ${attr.nodeName}")
                    }
                }
                val name = activity.getAttributeNS(ANDROID_NS, "name")
                val resolved = when {
                    name.startsWith(".") -> packagePrefix + name
                    name.startsWith("$packagePrefix.") -> name
                    else -> return Result.Bad("activity \"$name\" is outside $packagePrefix")
                }
                activity.setAttributeNS(ANDROID_NS, "android:name", resolved)
                fragments += activity
            }
        }
        if (fragments.isEmpty()) return Result.Bad("the manifest edit adds no activity")

        val baseRoot = baseDoc.documentElement
        val application = elements(baseRoot).firstOrNull { it.tagName == "application" }
            ?: return Result.Bad("the generated manifest has no <application>")
        for (fragment in fragments) {
            val imported = baseDoc.importNode(fragment, true) as Element
            application.appendChild(imported)
        }

        val text = try {
            val transformer = TransformerFactory.newInstance().newTransformer().apply {
                setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "no")
                setOutputProperty(OutputKeys.INDENT, "yes")
            }
            val writer = StringWriter()
            transformer.transform(DOMSource(baseDoc), StreamResult(writer))
            writer.toString()
        } catch (e: Exception) {
            return Result.Bad("the merged manifest could not be written: ${e.message}")
        }
        return Result.Ok(Merged(text, fragments.map { it.getAttributeNS(ANDROID_NS, "name") }))
    }

    private fun parse(xml: String): org.w3c.dom.Document {
        if (xml.contains("<!DOCTYPE", ignoreCase = true)) throw IllegalArgumentException("document type declarations are not allowed")
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            isExpandEntityReferences = false
        }
        return factory.newDocumentBuilder().parse(ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8)))
    }

    private fun elements(parent: Element): List<Element> {
        val out = mutableListOf<Element>()
        val nodes = parent.childNodes
        for (i in 0 until nodes.length) {
            val node: Node = nodes.item(i)
            if (node is Element) out += node
        }
        return out
    }
}
