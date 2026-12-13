package host.vorv.appbuild

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The wider plan slice 2 needs: more screens, and model files that are not Kotlin. */
class AppPlanSlice2Test {

    @Test
    fun `a five screen plan is accepted and its extra screens are named`() {
        val result = AppPlan.parse(fiveScreenJson())
        assertTrue("expected Ok, got $result", result is AppPlan.Result.Ok)
        val plan = (result as AppPlan.Result.Ok).plan
        assertEquals(5, plan.screens.size)
        assertEquals(listOf(0, 1, 2, 3, 4), plan.screens.indices.toList())
        assertEquals("About", plan.screens[3].title)
        assertEquals("extra_1", plan.screens[3].id)
        assertEquals("extra_2", plan.screens[4].id)
        assertEquals(5, plan.files.size)
        assertTrue("a layout must be a plannable file", plan.files.contains("res/layout/activity_home.xml"))
    }

    @Test
    fun `three screens are now refused, because slice 2 builds more`() {
        val three = """
            {"name":"Notes","slug":"notes","screens":[
              {"id":"home","title":"My notes"},
              {"id":"add","title":"New note"},
              {"id":"detail","title":"One note"}],
             "data_fields":["title","body"],"files":["Screens.kt"]}
        """.trimIndent()
        val result = AppPlan.parse(three)
        assertTrue("expected Bad, got $result", result is AppPlan.Result.Bad)
        assertTrue(
            "the refusal must say how many screens are needed: ${(result as AppPlan.Result.Bad).reason}",
            result.reason.contains("at least four"),
        )
    }

    @Test
    fun `an extra screen with the wrong id is refused`() {
        val bad = fiveScreenJson().replace("\"id\":\"extra_2\"", "\"id\":\"settings\"")
        val result = AppPlan.parse(bad)
        assertTrue("expected Bad, got $result", result is AppPlan.Result.Bad)
        assertTrue((result as AppPlan.Result.Bad).reason.contains("extra_2"))
    }

    @Test
    fun `a file outside the plan's own paths is refused`() {
        for (path in listOf("../evil.kt", "src/Evil.kt", "res/layout/../../x.xml", "Main.kt")) {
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
        ).replace("\"extra_1\",\"title\":\"About\"", "\"extra_1\",\"title\":\"About\"")
        val result = AppPlan.parse(nine)
        assertTrue("expected Bad, got $result", result is AppPlan.Result.Bad)
        assertTrue((result as AppPlan.Result.Bad).reason.contains("at most"))
    }
}
