package host.vorv.project

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Code review findings 5 and 6: a raw string's braces must not extend a
 * declaration, and a local `val` is not a property of the file.
 */
class SymbolExtractorRangesTest {

    @Test
    fun `a brace inside a multi-line raw string does not extend the declaration`() {
        val text = listOf(
            "fun a() {",
            "    val s = \"\"\"",
            "        {",
            "    \"\"\"",
            "}",
            "fun b() { }",
        ).joinToString("\n")

        val symbols = SymbolExtractor.extract("x.kt", text)
        val a = symbols.first { it.name == "a" }
        val b = symbols.first { it.name == "b" }

        assertEquals("a must end on its own closing brace", 5, a.endLine)
        assertEquals(6, b.startLine)
        assertEquals(6, b.endLine)
    }

    @Test
    fun `a local val is not a property declaration`() {
        val text = listOf(
            "fun f() {",
            "    val local = 1",
            "}",
            "class C {",
            "    val member = 2",
            "}",
            "val top = 3",
        ).joinToString("\n")

        val names = SymbolExtractor.extract("x.kt", text)
            .filter { it.kind == Symbol.Kind.PROPERTY }
            .map { it.name }

        assertFalse("a local variable must not become a property symbol", names.contains("local"))
        assertTrue("a class member is a property", names.contains("member"))
        assertTrue("a top-level property is a property", names.contains("top"))
    }
}
