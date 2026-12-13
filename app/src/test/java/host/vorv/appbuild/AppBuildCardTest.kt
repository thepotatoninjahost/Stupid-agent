package host.vorv.appbuild

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppBuildCardTest {

    @Test
    fun `the five lines are in the order he was promised`() {
        val card = AppBuildCard(read = "6 files", plan = "Notes", wrote = "1 of 1", built = "x", tested = "y")
        assertEquals(listOf("Read", "Plan", "Wrote", "Built", "Tested"), card.lines().map { it.first })
        assertEquals("6 files", card.lines()[0].second)
    }

    @Test
    fun `an empty line says not yet, never a guess`() {
        val card = AppBuildCard()
        assertTrue(card.lines().all { it.second == "not yet" })
    }

    @Test
    fun `the built line carries the real bytes and hash`() {
        val line = AppBuildCard.builtLine(214_806, "9f2c" + "a".repeat(60))
        assertTrue(line.contains("214806 bytes"))
        assertTrue(line.contains("sha256 9f2caaaaaaaaaaaa"))
    }

    @Test
    fun `the tested line never claims more than one run`() {
        val line = AppBuildCard.testedLine(11, 11, "host.vorv.app.notes")
        assertTrue(line.contains("11 of 11"))
        assertTrue(line.contains("checked in one run"))
        assertTrue(AppBuildCard.testedLine(0, 0, "x").contains("not tested"))
    }

    @Test
    fun `a partial test is not called a pass`() {
        val line = AppBuildCard.testedLine(9, 11, "x")
        assertTrue(line.contains("9 of 11"))
        assertTrue(line.contains("failed"))
        assertTrue(!line.contains("checked in one run"))
    }

    @Test
    fun `the chat summary carries the lines and the note`() {
        val text = AppBuildCard(built = "b", note = "built in 2 build(s)").summary()
        assertTrue(text.startsWith("App build"))
        assertTrue(text.contains("Built: b"))
        assertTrue(text.contains("built in 2 build(s)"))
    }
}
