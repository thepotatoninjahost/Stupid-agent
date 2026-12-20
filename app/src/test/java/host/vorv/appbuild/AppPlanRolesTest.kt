package host.vorv.appbuild

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Order 9: a large real app needs more than one global form. The plan can now
 * name a role for each screen and a filter for a list screen, and it may list
 * one file per screen plus Screens.kt (nine files for eight screens).
 */
class AppPlanRolesTest {

    private fun ledgerJson(): String = """
        {"name":"Money Manager","slug":"money_manager","screens":[
          {"id":"home","title":"Home","role":"home"},
          {"id":"income","title":"Income","role":"list","filter":"income"},
          {"id":"bills","title":"Bills","role":"list","filter":"bill"},
          {"id":"budgets","title":"Budgets","role":"list","filter":"budget"},
          {"id":"goals","title":"Savings Goals","role":"list","filter":"savings"},
          {"id":"add","title":"Add Entry","role":"add"},
          {"id":"edit","title":"Edit Entry","role":"edit"},
          {"id":"report","title":"Monthly Report","role":"report"}],
         "data_fields":["kind","name","amount","month","progress","note"],
         "files":["Screens.kt","res/layout/activity_home.xml","res/layout/activity_income.xml",
                  "res/layout/activity_bills.xml","res/layout/activity_budgets.xml",
                  "res/layout/activity_goals.xml","res/layout/activity_add.xml",
                  "res/layout/activity_edit.xml","res/layout/activity_report.xml"]}
    """.trimIndent()

    @Test
    fun `an eight screen ledger plan with roles is accepted and keeps every role`() {
        val result = AppPlan.parse(ledgerJson(), requireRoles = true)
        assertTrue("expected Ok, got $result", result is AppPlan.Result.Ok)
        val plan = (result as AppPlan.Result.Ok).plan
        assertEquals(8, plan.screens.size)
        assertTrue("the plan must use the adaptive scaffold", plan.adaptive)
        assertEquals("home", plan.screens[0].role)
        assertEquals("income", plan.screens[1].filter)
        assertEquals("edit", plan.screens[6].role)
        assertEquals(9, plan.files.size)
        val again = AppPlan.parse(plan.json(), requireRoles = true)
        assertTrue("the saved plan must parse back with its roles: $again", again is AppPlan.Result.Ok)
    }

    @Test
    fun `an older plan without roles still parses when roles are not required`() {
        val result = AppPlan.parse(fiveScreenJson())
        assertTrue("expected Ok, got $result", result is AppPlan.Result.Ok)
        val plan = (result as AppPlan.Result.Ok).plan
        assertFalse("an old plan must stay on the old scaffold", plan.adaptive)
    }

    @Test
    fun `a production plan with a screen missing its role is refused`() {
        val missing = ledgerJson().replace("\"role\":\"home\"", "\"role\":\"\"")
        val result = AppPlan.parse(missing, requireRoles = true)
        assertTrue("expected Bad, got $result", result is AppPlan.Result.Bad)
        assertTrue((result as AppPlan.Result.Bad).reason.contains("role"))
    }

    @Test
    fun `a filter on a non-list screen is refused`() {
        val bad = ledgerJson().replace("\"role\":\"home\"", "\"role\":\"home\",\"filter\":\"income\"")
        val result = AppPlan.parse(bad)
        assertTrue("expected Bad, got $result", result is AppPlan.Result.Bad)
        assertTrue((result as AppPlan.Result.Bad).reason.contains("filter"))
    }

    @Test
    fun `an unknown screen key is still refused`() {
        val bad = ledgerJson().replace("\"role\":\"home\"", "\"role\":\"home\",\"extra\":1")
        val result = AppPlan.parse(bad)
        assertTrue("expected Bad, got $result", result is AppPlan.Result.Bad)
    }
}
