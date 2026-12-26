package host.vorv.kernel

import org.junit.Assert.assertFalse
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
        assertFalse(TaskStatePrompt.isResumeRequest("what is the weather in Oslo", s))
        assertFalse(TaskStatePrompt.isResumeRequest("please discontinue the search", s))
    }

    @Test
    fun `a question never resumes old work, even the very same question`() {
        // The owner's screenshot: he asked "when did you learn" and the app
        // offered to search for WifiScanner.java, because an earlier stopped
        // task whose prompt was that same question was treated as resumable.
        val s = state().copy(prompt = "when did you learn")
        assertFalse(TaskStatePrompt.isResumeRequest("when did you learn", s))
        assertFalse(TaskStatePrompt.isResumeRequest("when did you learn?", s))
        assertFalse(TaskStatePrompt.isResumeRequest("why did the build fail", s))
        assertFalse(TaskStatePrompt.isResumeRequest("tell me what you learned", s))
        // Even a verbatim repeat of a question-shaped checkpoint is a question,
        // not a resumption — unless he explicitly says continue.
        val q = state().copy(prompt = "tell me about your training")
        assertFalse(TaskStatePrompt.isResumeRequest("tell me about your training", q))
        assertTrue(TaskStatePrompt.isResumeRequest("continue", q))
    }

    @Test
    fun `cancelling a task never resumes it`() {
        // "tell me again" style refusals used to CONTAIN a continuation phrase
        // ("try again"), so the task he was cancelling came straight back.
        val s = state()
        assertFalse(TaskStatePrompt.isResumeRequest("stop, don't try again", s))
        assertFalse(TaskStatePrompt.isResumeRequest("don't continue", s))
        assertFalse(TaskStatePrompt.isResumeRequest("no, do not keep going", s))
        assertFalse(TaskStatePrompt.isResumeRequest("cancel and forget it", s))
        assertFalse(TaskStatePrompt.isResumeRequest("stop", s))
    }

    @Test
    fun `an explicit request to continue still resumes`() {
        val s = state()
        assertTrue(TaskStatePrompt.isResumeRequest("can you continue?", s))
        assertTrue(TaskStatePrompt.isResumeRequest("keep going", s))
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
