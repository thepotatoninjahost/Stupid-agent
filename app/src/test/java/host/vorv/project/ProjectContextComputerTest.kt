package host.vorv.project

import org.junit.Assert.assertTrue
import org.junit.Test

/** docs/RULES.md: the prompt the agent reads must include Vorv's own computer. */
class ProjectContextComputerTest {

    private fun summary(ready: Boolean, paths: List<String> = emptyList()) = ComputerFiles.Summary(
        ready = ready,
        home = "/root",
        root = "/",
        paths = paths,
        note = if (ready) null else ComputerFiles.NOT_READY,
    )

    @Test
    fun `the computer section names its home and root and real paths`() {
        val section = ProjectContext.build(
            null, "fix the build", computer = summary(true, listOf("/root/todo.md", "/etc")),
        )

        assertTrue("the section must exist: $section", section.contains("## Vorv's own computer"))
        assertTrue("the home must be named: $section", section.contains("/root"))
        assertTrue("the root must be named: $section", section.contains("root is /"))
        assertTrue("a real path must be listed: $section", section.contains("/root/todo.md"))
        assertTrue(
            "the model must be told which place to read: $section",
            section.contains("place=\"computer\""),
        )
    }

    @Test
    fun `a computer that is not set up is one plain line in the prompt`() {
        val section = ProjectContext.build(null, "fix the build", computer = summary(false))

        assertTrue(section.contains("## Vorv's own computer"))
        assertTrue(section.contains("not set up"))
        assertTrue("the phone sentence stays: $section", section.contains("No project folder is open"))
    }

    @Test
    fun `without a computer the prompt is exactly as before`() {
        val section = ProjectContext.build(null, "fix the build")

        assertTrue(
            "the old text must not change for callers that know no computer: $section",
            section == "## Project\nNo project folder is open. Until the owner picks one, you cannot " +
                "read their code — say so instead of guessing what it contains.",
        )
    }
}
