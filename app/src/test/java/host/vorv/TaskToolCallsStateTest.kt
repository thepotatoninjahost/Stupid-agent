package host.vorv

import host.vorv.data.entity.ToolCall
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * A-91: the tasks screen rendered one screen-global tool-call list under
 * whichever card was expanded. The list now carries the id it was fetched for,
 * and the screen asks for that id.
 *
 * These cases exercise the pure id-matching rule. They do not run the Room
 * query or Compose, so they do not prove the loading/error text's pixels; they
 * prove a list fetched for task A is never handed to task B.
 */
class TaskToolCallsStateTest {

    private val call = ToolCall(
        taskId = "task-a",
        iteration = 1,
        toolName = "shell",
        inputJson = "{}",
        outputJson = "ok",
        exitCode = 0,
        durationMs = 5,
    )

    @Test
    fun `a list fetched for one task is not returned for another`() {
        val state = AgentState(
            expandedTaskId = "task-b",
            toolCallsForTask = listOf(call),
            toolCallsLoadedFor = "task-a",
        )

        assertNull("B must not render A's calls", state.toolCallsForTask("task-b"))
        assertEquals(listOf(call), state.toolCallsForTask("task-a"))
    }

    @Test
    fun `a task whose query has not returned is null, not an empty list`() {
        val state = AgentState(expandedTaskId = "task-a", toolCallsLoadedFor = null)

        assertNull("null means still loading", state.toolCallsForTask("task-a"))
    }

    @Test
    fun `an empty result for the matching task is an empty list`() {
        val state = AgentState(
            expandedTaskId = "task-a",
            toolCallsForTask = emptyList(),
            toolCallsLoadedFor = "task-a",
        )

        assertEquals(emptyList<ToolCall>(), state.toolCallsForTask("task-a"))
    }
}
