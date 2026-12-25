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
    fun `a calculator plan with its own screens and fields is accepted`() {
        val calculator = """
            {"name":"Calculator","slug":"calculator","screens":[
              {"id":"calc","title":"Calculator"},
              {"id":"history","title":"History"}],
             "data_fields":["expression","result"],"files":["Screens.kt"]}
        """.trimIndent()
        val result = AppPlan.parse(calculator)
        assertTrue("expected Ok, got $result", result is AppPlan.Result.Ok)
        val plan = (result as AppPlan.Result.Ok).plan
        assertEquals(listOf("calc", "history"), plan.screens.map { it.id })
        assertEquals(listOf("expression", "result"), plan.dataFields)
        assertEquals("Main", plan.activityClass(plan.screens[0]))
        assertEquals("HistoryActivity", plan.activityClass(plan.screens[1]))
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
    fun `a screen id with a capital is refused`() {
        val bad = good.replace("\"id\": \"add\"", "\"id\": \"Add\"")
        val result = AppPlan.parse(bad)
        assertTrue(result is AppPlan.Result.Bad)
        assertTrue((result as AppPlan.Result.Bad).reason.contains("id"))
    }

    @Test
    fun `no screens at all is refused`() {
        val bad = """
            {"name":"Notes","slug":"notes","screens":[],
             "data_fields":["title","body"],"files":["Screens.kt"]}
        """.trimIndent()
        val result = AppPlan.parse(bad)
        assertTrue(result is AppPlan.Result.Bad)
        assertTrue((result as AppPlan.Result.Bad).reason.contains("at least 1"))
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
    fun `data fields must be one to six safe names`() {
        val empty = good.replace("[\"title\", \"body\"]", "[]")
        assertTrue(AppPlan.parse(empty) is AppPlan.Result.Bad)
        val seven = good.replace("[\"title\", \"body\"]", "[\"a\",\"b\",\"c\",\"d\",\"e\",\"f\",\"g\"]")
        assertTrue(AppPlan.parse(seven) is AppPlan.Result.Bad)
        val reserved = good.replace("[\"title\", \"body\"]", "[\"id\",\"body\"]")
        assertTrue(AppPlan.parse(reserved) is AppPlan.Result.Bad)
        val keyword = good.replace("[\"title\", \"body\"]", "[\"class\",\"body\"]")
        assertTrue(AppPlan.parse(keyword) is AppPlan.Result.Bad)
        val upper = good.replace("[\"title\", \"body\"]", "[\"Title\",\"body\"]")
        assertTrue(AppPlan.parse(upper) is AppPlan.Result.Bad)
    }

    @Test
    fun `no JSON object at all is refused with a plain sentence`() {
        val result = AppPlan.parse("I will build a notes app for you.")
        assertTrue(result is AppPlan.Result.Bad)
        assertTrue((result as AppPlan.Result.Bad).reason.contains("no JSON"))
    }
}
