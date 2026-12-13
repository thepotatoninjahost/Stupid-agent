package host.vorv.appbuild

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CompileErrorTest {

    @Test
    fun `a Kotlin error names the file the line and the message`() {
        val out = "e: file:///data/user/0/host.vorv/files/computer/projects/notes/Screens.kt:12:5: " +
            "unresolved reference: Buton"
        val diag = CompileError.parse(out).single()
        assertEquals("Screens.kt", diag.name)
        assertEquals(12, diag.line)
        assertTrue(diag.message.contains("unresolved reference"))
    }

    @Test
    fun `a Kotlin error without a column still parses`() {
        val out = "e: /tmp/app/Store.kt:7: expecting a top level declaration"
        val diag = CompileError.parse(out).single()
        assertEquals("Store.kt", diag.name)
        assertEquals(7, diag.line)
    }

    @Test
    fun `a javac error parses too`() {
        val out = "/data/app/Main.java:31: error: cannot find symbol"
        val diag = CompileError.parse(out).single()
        assertEquals("Main.java", diag.name)
        assertEquals(31, diag.line)
        assertTrue(diag.message.contains("cannot find symbol"))
    }

    @Test
    fun `warning lines and prose are not diagnostics`() {
        val out = """
            warning: some warning
            BUILD FAILED
            e: file:///x/Screens.kt:3:2: real error
        """.trimIndent()
        assertEquals(1, CompileError.parse(out).size)
    }

    @Test
    fun `first picks the diagnostic about a file this job wrote`() {
        val out = """
            e: file:///x/Other.kt:1:1: unrelated
            e: file:///x/Screens.kt:9:1: this one
        """.trimIndent()
        val diag = CompileError.first(out, listOf("Screens.kt"))
        assertEquals(9, diag?.line)
        assertNull(CompileError.first(out, listOf("Missing.kt")))
    }

    @Test
    fun `the repair prompt carries the line and the current file`() {
        val diag = CompileError.Diagnostic("/x/Screens.kt", 2, "unresolved reference: X")
        val prompt = CompileError.repairPrompt(diag, "Screens.kt", "package app\nval y = X")
        assertTrue(prompt.contains("Line 2"))
        assertTrue(prompt.contains("1: package app"))
        assertTrue(prompt.contains("2: val y = X"))
        assertTrue(prompt.contains("Return the COMPLETE corrected Screens.kt"))
    }
}
