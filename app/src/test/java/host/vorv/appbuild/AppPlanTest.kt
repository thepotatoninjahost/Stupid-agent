package host.vorv.appbuild

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppPlanTest {

    private val good = """
        {
          "name": "Notes",
          "slug": "notes",
          "screens": [
            {"id": "home", "title": "My notes"},
            {"id": "add", "title": "New note"},
            {"id": "detail", "title": "One note"},
            {"id": "extra_1", "title": "About"}
          ],
          "data_fields": ["title", "body"],
          "files": ["Screens.kt"]
        }
    """.trimIndent()

    @Test
    fun `a strict plan is accepted`() {
        val result = AppPlan.parse(good)
        assertTrue("expected Ok, got $result", result is AppPlan.Result.Ok)
        val plan = (result as AppPlan.Result.Ok).plan
        assertEquals("Notes", plan.name)
        assertEquals("notes", plan.slug)
        assertEquals(listOf("My notes", "New note", "One note", "About"), plan.screens.map { it.title })
        assertEquals(listOf("title", "body"), plan.dataFields)
        assertEquals(listOf("Screens.kt"), plan.files)
    }

    @Test
    fun `a markdown fence around the JSON is tolerated, the JSON is still checked`() {
        val fenced = "```json\n$good\n```"
        assertTrue(AppPlan.parse(fenced) is AppPlan.Result.Ok)
    }

    @Test
    fun `an unknown key is refused, not ignored`() {
        val bad = good.replace("\"name\": \"Notes\",", "\"name\": \"Notes\", \"extra\": 1,")
        val result = AppPlan.parse(bad)
        assertTrue(result is AppPlan.Result.Bad)
        assertTrue((result as AppPlan.Result.Bad).reason.contains("not allowed: extra"))
    }

    @Test
    fun `a screen with the wrong id is refused`() {
        val bad = good.replace("\"id\": \"add\"", "\"id\": \"editor\"")
        val result = AppPlan.parse(bad)
        assertTrue(result is AppPlan.Result.Bad)
        assertTrue((result as AppPlan.Result.Bad).reason.contains("add"))
    }

    @Test
    fun `fewer than four screens are refused`() {
        val bad = """
            {"name":"Notes","slug":"notes","screens":[
              {"id":"home","title":"My notes"},
              {"id":"add","title":"New note"}],
             "data_fields":["title","body"],"files":["Screens.kt"]}
        """.trimIndent()
        val result = AppPlan.parse(bad)
        assertTrue(result is AppPlan.Result.Bad)
        assertTrue((result as AppPlan.Result.Bad).reason.contains("at least four"))
    }

    @Test
    fun `files must start with Screens kt and may not take a scaffold file`() {
        val noScreens = good.replace("\"files\": [\"Screens.kt\"]", "\"files\": [\"Ui.kt\"]")
        assertTrue(AppPlan.parse(noScreens) is AppPlan.Result.Bad)
        val takesMain = good.replace("\"files\": [\"Screens.kt\"]", "\"files\": [\"Screens.kt\", \"Main.kt\"]")
        assertTrue(AppPlan.parse(takesMain) is AppPlan.Result.Bad)
    }

    @Test
    fun `a slug with a capital or a leading digit is refused`() {
        assertTrue(AppPlan.parse(good.replace("\"slug\": \"notes\"", "\"slug\": \"Notes\"")) is AppPlan.Result.Bad)
        assertTrue(AppPlan.parse(good.replace("\"slug\": \"notes\"", "\"slug\": \"1notes\"")) is AppPlan.Result.Bad)
    }

    @Test
    fun `data fields must be exactly title and body`() {
        val bad = good.replace("[\"title\", \"body\"]", "[\"title\"]")
        assertTrue(AppPlan.parse(bad) is AppPlan.Result.Bad)
    }

    @Test
    fun `no JSON object at all is refused with a plain sentence`() {
        val result = AppPlan.parse("I will build a notes app for you.")
        assertTrue(result is AppPlan.Result.Bad)
        assertTrue((result as AppPlan.Result.Bad).reason.contains("no JSON"))
    }
}
