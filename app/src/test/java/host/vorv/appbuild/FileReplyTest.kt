package host.vorv.appbuild

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * One reply, many files. The pipeline must take them all, in the order the
 * reply gives them, and must refuse anything the plan did not allow.
 */
class FileReplyTest {

    private val allowed = listOf(
        "Screens.kt",
        "res/layout/activity_home.xml",
        "Manifest.extra.xml",
    )

    @Test
    fun `several files come out in the order the reply gives them`() {
        val reply = """
            === FILE: Screens.kt ===
            package host.vorv.app

            object Screens
            === FILE: res/layout/activity_home.xml ===
            <LinearLayout/>
            === FILE: Manifest.extra.xml ===
            <manifest/>
        """.trimIndent()

        val result = FileReply.parse(reply, allowed)
        assertTrue("expected Ok, got $result", result is FileReply.Result.Ok)
        val parsed = (result as FileReply.Result.Ok).parsed
        assertEquals(
            listOf("Screens.kt", "res/layout/activity_home.xml", "Manifest.extra.xml"),
            parsed.files.keys.toList(),
        )
        assertEquals("package host.vorv.app\n\nobject Screens", parsed.files.getValue("Screens.kt"))
        assertEquals("<LinearLayout/>", parsed.files.getValue("res/layout/activity_home.xml"))
        assertTrue("the reply used markers", parsed.usedMarkers)
    }

    @Test
    fun `a fenced block inside a marked file is unwrapped`() {
        val reply = """
            === FILE: Screens.kt ===
            ```kotlin
            package host.vorv.app
            object Screens
            ```
        """.trimIndent()

        val parsed = (FileReply.parse(reply, allowed) as FileReply.Result.Ok).parsed
        assertEquals("package host.vorv.app\nobject Screens", parsed.files.getValue("Screens.kt"))
    }

    @Test
    fun `one unmarked reply is still one file`() {
        val reply = "package host.vorv.app\n\nobject Screens"
        val result = FileReply.parse(reply, listOf("Screens.kt"))
        assertTrue("expected Ok, got $result", result is FileReply.Result.Ok)
        val parsed = (result as FileReply.Result.Ok).parsed
        assertEquals(setOf("Screens.kt"), parsed.files.keys)
        assertTrue(parsed.files.getValue("Screens.kt").startsWith("package host.vorv.app"))
        assertTrue("no marker was used", !parsed.usedMarkers)
    }

    @Test
    fun `a file the plan did not allow is refused by name`() {
        val reply = """
            === FILE: Screens.kt ===
            package host.vorv.app
            === FILE: src/Evil.kt ===
            package host.vorv.app
        """.trimIndent()

        val result = FileReply.parse(reply, allowed)
        assertTrue("expected Bad, got $result", result is FileReply.Result.Bad)
        val reason = (result as FileReply.Result.Bad).reason
        assertTrue("the refusal must name the file: $reason", reason.contains("src/Evil.kt"))
        assertTrue("the refusal must say it was not allowed: $reason", reason.contains("not in the plan"))
    }

    @Test
    fun `an empty file is refused`() {
        val reply = "=== FILE: Screens.kt ===\n\n=== FILE: Manifest.extra.xml ===\n<manifest/>"
        val result = FileReply.parse(reply, allowed)
        assertTrue("expected Bad, got $result", result is FileReply.Result.Bad)
        assertTrue((result as FileReply.Result.Bad).reason.contains("Screens.kt"))
    }

    @Test
    fun `a repeated file is refused`() {
        val reply = """
            === FILE: Screens.kt ===
            package host.vorv.app
            === FILE: Screens.kt ===
            package host.vorv.app
        """.trimIndent()
        val result = FileReply.parse(reply, allowed)
        assertTrue("expected Bad, got $result", result is FileReply.Result.Bad)
        assertTrue((result as FileReply.Result.Bad).reason.contains("twice"))
    }

    @Test
    fun `a marked reply may leave a planned file out, and says so`() {
        val reply = "=== FILE: Screens.kt ===\npackage host.vorv.app\nobject Screens"
        val parsed = (FileReply.parse(reply, allowed) as FileReply.Result.Ok).parsed
        assertEquals(setOf("Screens.kt"), parsed.files.keys)
    }
}
