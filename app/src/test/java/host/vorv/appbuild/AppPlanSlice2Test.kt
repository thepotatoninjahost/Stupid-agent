package host.vorv.appbuild

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The wider plan: more screens with their own ids, and model files that are not Kotlin. */
class AppPlanSlice2Test {

    @Test
    fun `a five screen plan is accepted and its screens are named`() {
        val result = AppPlan.parse(fiveScreenJson())
        assertTrue("expected Ok, got $result", result is AppPlan.Result.Ok)
        val plan = (result as AppPlan.Result.Ok).plan
        assertEquals(5, plan.screens.size)
        assertEquals(listOf("home", "add", "detail", "extra_1", "extra_2"), plan.screens.map { it.id })
        assertEquals("About", plan.screens[3].title)
        assertEquals(5, plan.files.size)
        assertTrue("a layout must be a plannable file", plan.files.contains("res/layout/activity_home.xml"))
    }

    @Test
    fun `three screens with their own ids are accepted`() {
        val three = """
            {"name":"Notes","slug":"notes","screens":[
              {"id":"list","title":"My notes"},
              {"id":"editor","title":"New note"},
              {"id":"reader","title":"One note"}],
             "data_fields":["title","body"],"files":["Screens.kt"]}
        """.trimIndent()
        val result = AppPlan.parse(three)
        assertTrue("expected Ok, got $result", result is AppPlan.Result.Ok)
        val plan = (result as AppPlan.Result.Ok).plan
        assertEquals(listOf("list", "editor", "reader"), plan.screens.map { it.id })
        assertEquals("EditorActivity", plan.activityClass(plan.screens[1]))
    }

    @Test
    fun `two screens that make the same activity class are refused`() {
        val bad = fiveScreenJson().replace("\"id\":\"extra_2\"", "\"id\":\"extra1\"")
        val result = AppPlan.parse(bad)
        assertTrue("expected Bad, got $result", result is AppPlan.Result.Bad)
        assertTrue((result as AppPlan.Result.Bad).reason.contains("same activity class"))
    }

    @Test
    fun `a file outside the plan's own paths is refused`() {
        for (path in listOf("../evil.kt", "src/Evil.kt", "res/layout/../../x.xml", "Main.kt", "Extra1Activity.kt")) {
            val bad = fiveScreenJson().replace("ExtraInfo.kt", path)
            val result = AppPlan.parse(bad)
            assertTrue("$path must be refused, got $result", result is AppPlan.Result.Bad)
        }
    }

    @Test
    fun `nine screens are refused`() {
        val extras = (1..6).joinToString(",") { "{\"id\":\"extra_$it\",\"title\":\"Extra $it\"}" }
        val nine = fiveScreenJson().replace(
            "{\"id\":\"extra_2\",\"title\":\"Settings\"}",
            "{\"id\":\"extra_2\",\"title\":\"Settings\"},$extras",
        )
        val result = AppPlan.parse(nine)
        assertTrue("expected Bad, got $result", result is AppPlan.Result.Bad)
        assertTrue((result as AppPlan.Result.Bad).reason.contains("at most"))
    }
}
