package host.vorv.appbuild

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The step list a job runs, made from the plan the model produced.
 *
 * No phone and no model here: this is the contract the rest of the job obeys.
 * One step per screen and per file is the whole point of slice 3, so a single
 * "build the app" step must fail this test.
 */
class JobStepsTest {

    @Test
    fun `an eight screen plan becomes one step per screen and per file`() {
        val plan = eightScreenPlan()
        val steps = JobSteps.forPlan(plan)
        val ids = steps.map { it.id }

        assertEquals("the job must start by planning", "plan", ids.first())
        assertTrue("the plan must be followed by the read step", ids.indexOf("read") in 1..2)
        assertTrue("the shell comes after the read", ids.indexOf("shell") > ids.indexOf("read"))

        val screenSteps = steps.filter { it.id.startsWith("screen:") }
        assertEquals("one step per screen", plan.screens.size, screenSteps.size)
        assertEquals(
            "the screen steps must follow the plan's order",
            plan.screens.map { "screen:${it.id}" },
            screenSteps.map { it.id },
        )
        assertTrue("a screen step must name its screen", screenSteps.first().title.contains("home"))

        assertTrue(ids.contains("content:${AppPlan.REQUIRED_FILE}"))
        val featureIds = steps.filter { it.id.startsWith("file:") }.map { it.id.removePrefix("file:") }
        assertEquals(
            "one step per plan file that is not a layout and not the content file",
            listOf("res/values/model.xml", "Manifest.extra.xml", "ExtraInfo.kt"),
            featureIds,
        )
        assertTrue("a build step is needed", ids.contains("build"))
        assertEquals("the phone test is the last step", "test", ids.last())

        assertEquals("a step id may not repeat", ids.size, ids.toSet().size)
        assertTrue("a new step starts waiting", steps.all { it.status == StepStatus.WAITING })
        assertTrue("a new step has no attempts", steps.all { it.attempts == 0 })
        assertEquals("eight screens, six files, and five fixed steps", 17, steps.size)
    }

    @Test
    fun `an app with four screens and one file has no feature steps`() {
        val plan = fiveScreenPlan().copy(files = listOf("Screens.kt"))
        val steps = JobSteps.forPlan(plan)
        assertTrue(steps.none { it.id.startsWith("file:") })
        assertTrue(steps.any { it.id == "content:Screens.kt" })
    }
}
