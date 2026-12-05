package host.vorv.kernel

import org.junit.Assert.assertTrue
import org.junit.Test

class TaskStatePromptTest {

    private val now = 1_800_000_000_000L

    private fun state() = TaskState(
        taskId = "t-1",
        prompt = "Build the release APK and report its size",
        startedAt = now - 12 * 60_000,
        updatedAt = now - 2 * 60_000,
        status = TaskState.INTERRUPTED,
        steps = listOf(
            TaskState.Step(
                iteration = 1,
                tool = "shell",
                ok = true,
                output = "assembleRelease completed",
                durationMs = 1_200,
                ts = now - 10 * 60_000,
            ),
            TaskState.Step(
                iteration = 2,
                tool = "file_list",
                ok = false,
                output = "",
                error = "workspace not set",
                durationMs = 5,
                ts = now - 5 * 60_000,
            ),
        ),
    )

    @Test
    fun `the prompt states the original task and every recorded step`() {
        val text = TaskStatePrompt.section(state(), now)
        assertTrue(text.contains("Build the release APK"))
        assertTrue(text.contains("shell"))
        assertTrue(text.contains("ok in 1200ms"))
        assertTrue(text.contains("assembleRelease completed"))
        assertTrue(text.contains("file_list"))
        assertTrue(text.contains("FAILED: workspace not set"))
        assertTrue("the model must be told to continue, not restart", text.contains("Do not begin the task again"))
        assertTrue(text.contains("12 min before"))
    }

    @Test
    fun `an empty checkpoint says so instead of pretending it has steps`() {
        val text = TaskStatePrompt.section(state().copy(steps = emptyList()), now)
        assertTrue(text.contains("No tool step completed"))
    }

    @Test
    fun `old steps are omitted with a count, not silently`() {
        val steps = (1..20).map {
            TaskState.Step(it, "shell", true, "ok", durationMs = 1, ts = now)
        }
        val text = TaskStatePrompt.section(state().copy(steps = steps), now, maxSteps = 5)
        assertTrue("15 earlier step(s)", text.contains("15 earlier step(s)"))
        assertTrue("the newest step must be shown", text.contains("20. shell"))
    }

    @Test
    fun `a continuation request is recognised, an unrelated one is not`() {
        val s = state()
        assertTrue(TaskStatePrompt.isResumeRequest("continue", s))
        assertTrue(TaskStatePrompt.isResumeRequest("try again please", s))
        assertTrue(TaskStatePrompt.isResumeRequest("build the release APK and report its size", s))
        assertTrue(!TaskStatePrompt.isResumeRequest("what is the weather in Oslo", s))
    }

    @Test
    fun `a long step output is clipped with exact counts`() {
        val steps = listOf(
            TaskState.Step(1, "shell", true, "y".repeat(2_000), durationMs = 1, ts = now),
        )
        val text = TaskStatePrompt.section(state().copy(steps = steps), now, maxStepChars = 100)
        assertTrue(text.contains("cut at 100 chars"))
        assertTrue(text.contains("1900 of 2000 omitted"))
    }
}
