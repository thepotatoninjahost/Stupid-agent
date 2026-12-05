package host.vorv.kernel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskStateTest {

    @Test
    fun `a short output is stored whole`() {
        assertEquals("BUILD SUCCESSFUL", TaskState.bounded("BUILD SUCCESSFUL"))
    }

    @Test
    fun `a long output is cut with exact counts, never silently`() {
        val text = "x".repeat(10_000)
        val cut = TaskState.bounded(text, max = 1_000)
        assertTrue(cut.startsWith("x".repeat(1_000)))
        assertTrue("the cut must be announced", cut.contains("cut at 1000 chars"))
        assertTrue("the omitted count must be exact", cut.contains("9000 of 10000 chars omitted"))
    }

    @Test
    fun `a step is appended with its real result`() {
        val state = TaskState(
            taskId = "t",
            prompt = "build it",
            startedAt = 1,
            updatedAt = 1,
        )
        val next = state.withStep(
            TaskState.Step(
                iteration = 3,
                tool = "shell",
                ok = false,
                output = "",
                stderr = "error: missing semicolon",
                error = "exit 1",
                durationMs = 42,
                ts = 2,
            ),
            now = 2,
        )
        assertEquals(1, next.steps.size)
        assertEquals("shell", next.steps.single().tool)
        assertEquals("error: missing semicolon", next.steps.single().stderr)
        assertEquals(2, next.updatedAt)
    }
}
