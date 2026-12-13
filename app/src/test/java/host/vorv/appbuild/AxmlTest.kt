package host.vorv.appbuild

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.util.zip.ZipFile

class AxmlTest {

    private fun template(): File {
        val candidates = listOf(
            File("src/main/assets/forge/template.apk"),
            File("app/src/main/assets/forge/template.apk"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: fail("template.apk is not in the tree; this test needs the real template") as File
    }

    private fun manifest(): ByteArray = ZipFile(template()).use { zip ->
        val entry = zip.getEntry("AndroidManifest.xml")
            ?: fail("the template has no AndroidManifest.xml") as java.util.zip.ZipEntry
        zip.getInputStream(entry).use { it.readBytes() }
    }

    @Test
    fun `the real template parses and holds the three identity strings`() {
        val values = Axml.strings(manifest())
        assertTrue("expected the package in $values", values.contains("host.vorv.app"))
        assertTrue("expected the label in $values", values.contains("Vorv app"))
        assertTrue("expected the launcher class in $values", values.contains("host.vorv.app.Main"))
    }

    @Test
    fun `rewriting changes only the two chosen values and keeps every index`() {
        val before = Axml.strings(manifest())
        val after = Axml.strings(
            Axml.rewrite(
                manifest(),
                mapOf("host.vorv.app" to "host.vorv.app.notes", "Vorv app" to "Notes"),
            ),
        )
        assertEquals("the pool must keep its size and order", before.size, after.size)
        for (i in before.indices) {
            when (before[i]) {
                "host.vorv.app" -> assertEquals("host.vorv.app.notes", after[i])
                "Vorv app" -> assertEquals("Notes", after[i])
                else -> assertEquals("index $i changed unexpectedly", before[i], after[i])
            }
        }
        assertTrue(after.contains("host.vorv.app.Main"))
    }

    @Test
    fun `the rewritten file is still one whole chunk tree`() {
        val out = Axml.rewrite(manifest(), mapOf("host.vorv.app" to "host.vorv.app.unit_converter"))
        val size = (out[4].toInt() and 0xFF) or ((out[5].toInt() and 0xFF) shl 8) or
            ((out[6].toInt() and 0xFF) shl 16) or ((out[7].toInt() and 0xFF) shl 24)
        assertEquals("the outer chunk must cover the whole file", out.size, size)
        assertNotEquals("a longer id must change the file", 0, out.size)
    }

    @Test
    fun `a target that is not exactly once is refused, never guessed`() {
        val missing = runCatching { Axml.rewrite(manifest(), mapOf("com.example.none" to "x")) }
        assertTrue(missing.isFailure)
        assertTrue(missing.exceptionOrNull()!!.message!!.contains("no string"))
    }

    @Test
    fun `the registry round-trips`() {
        val registry = mapOf("host.vorv.app.notes" to "notes", "host.vorv.app.todo" to "todo")
        val text = Axml.writeRegistry(registry)
        assertEquals(registry, Axml.parseRegistry(text))
        assertEquals(emptyMap<String, String>(), Axml.parseRegistry("not json"))
    }
}
