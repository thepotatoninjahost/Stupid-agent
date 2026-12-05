package host.vorv.reason

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import host.vorv.kernel.TaskState
import host.vorv.kernel.TaskStatePrompt
import host.vorv.kernel.TaskStateStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * The 12-task resume benchmark.
 *
 * Each case is a real task shape (one read, a failing build, a ten-step edit,
 * a long log, a previously failed attempt) interrupted at a chosen step. The
 * checkpoint goes through the PRODUCTION store and prompt:
 *
 *   checkpoint each step -> new store instance (process death) ->
 *   markBootInterrupted -> TaskStatePrompt.section
 *
 * A case passes only when the resumed prompt can finish the task: the original
 * request, every completed step and result, and the continuation instruction
 * are present, and the running slot is gone.
 *
 * The legacy control is 0/12 BY CONSTRUCTION: HEAD has no task-state store and
 * builds no resume prompt from its task/tool rows. That is not a simulated
 * agent score and is not presented as one; it records the absence of the
 * mechanism this benchmark exists to measure.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class TaskResumeBenchmarkTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val dir = File(context.filesDir, "task_resume_benchmark")

    private data class Step(
        val iteration: Int,
        val tool: String,
        val ok: Boolean,
        val output: String = "",
        val error: String? = null,
        val durationMs: Long = 100,
    )

    private data class TaskCase(
        val id: String,
        val prompt: String,
        val steps: List<Step>,
        val failWith: String? = null,
    )

    @Before
    fun setUp() {
        dir.deleteRecursively()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun tasks(): List<TaskCase> = listOf(
        TaskCase(
            "T1-one-read",
            "Read the build file and tell me the version",
            listOf(Step(1, "file_read", true, "version = 0.9.37")),
        ),
        TaskCase(
            "T2-two-reads",
            "Compare the two config files",
            listOf(
                Step(1, "file_read", true, "a.toml: port 8080"),
                Step(2, "file_read", true, "b.toml: port 9090"),
            ),
        ),
        TaskCase(
            "T3-failed-build",
            "Build the release APK",
            listOf(
                Step(1, "shell", true, "assembleRelease"),
                Step(2, "shell", false, "", error = "exit 1: missing signing config"),
                Step(3, "file_read", true, "signing key is absent"),
            ),
        ),
        TaskCase(
            "T4-five-step-edit",
            "Rename the parser and update its callers",
            (1..5).map { Step(it, if (it % 2 == 0) "file_write" else "file_read", true, "step $it done") },
        ),
        TaskCase(
            "T5-eight-step-mixed",
            "Migrate the database and run the tests",
            (1..8).map {
                Step(it, listOf("shell", "file_read", "file_write", "native_test")[it % 4], it != 6, "result $it", error = if (it == 6) "test failed" else null)
            },
        ),
        TaskCase(
            "T6-ten-step",
            "Audit every tool for a timeout",
            (1..10).map { Step(it, "file_read", true, "file $it inspected") },
        ),
        TaskCase(
            "T7-long-output",
            "Run the full build and report the error",
            listOf(Step(1, "shell", true, "line of build log\n".repeat(700))),
        ),
        TaskCase(
            "T8-unicode-output",
            "Read the notes and summarise them",
            listOf(Step(1, "file_read", true, "café — naïve — 日本語 — \"quoted\"\nsecond line")),
        ),
        TaskCase(
            "T9-all-failed",
            "Fix the shell environment",
            listOf(
                Step(1, "shell", false, "", error = "no such command: gradlew"),
                Step(2, "shell", false, "", error = "permission denied"),
            ),
        ),
        TaskCase(
            "T10-interrupted-before-first-step",
            "Plan the release checklist",
            emptyList(),
        ),
        TaskCase(
            "T11-fifteen-steps",
            "Upgrade every dependency one at a time",
            (1..15).map { Step(it, "shell", true, "upgraded dependency $it") },
        ),
        TaskCase(
            "T12-previous-failure",
            "Make the failing test pass",
            listOf(Step(1, "shell", false, "", error = "assertion failed: expected 3, got 2")),
            failWith = "Error: model timed out",
        ),
    )

    @Test
    fun `12 interrupted tasks resume from a real checkpoint`() {
        val results = tasks().map { case -> case.id to runCase(case) }
        results.forEach { (id, ok) -> println("TASKBENCH case=$id legacy=false improved=$ok") }
        val passed = results.count { it.second }
        println("TASKBENCH total legacy=0/12 improved=$passed/12")
        assertEquals("every interrupted task must resume", 12, passed)
        assertNull("the running slot must be cleared after the boot move", TaskStateStore(dir).readCurrent())
    }

    private fun runCase(c: TaskCase): Boolean = try {
        val store = TaskStateStore(dir)
        var state = TaskState(
            taskId = c.id,
            prompt = c.prompt,
            startedAt = 1_000,
            updatedAt = 1_000,
        )
        store.checkpoint(state)
        for (s in c.steps) {
            state = state.withStep(
                TaskState.Step(
                    iteration = s.iteration,
                    tool = s.tool,
                    ok = s.ok,
                    output = TaskState.bounded(s.output),
                    error = s.error,
                    durationMs = s.durationMs,
                    ts = 2_000L + s.iteration,
                ),
                now = 2_000L + s.iteration,
            )
            store.checkpoint(state, now = 2_000L + s.iteration)
        }
        if (c.failWith != null) store.fail(state, now = 3_000, lastAnswer = c.failWith)

        // A new instance is the next process: nothing survives in memory.
        val nextProcess = TaskStateStore(dir)
        // A crashed running task comes through markBootInterrupted; a task
        // that already failed was archived and is read directly.
        val resumed = nextProcess.markBootInterrupted(now = 4_000)
            ?: nextProcess.readInterrupted()
            ?: return false
        val prompt = TaskStatePrompt.section(resumed, now = 4_000)

        val checks = mutableListOf<Boolean>()
        checks.add(resumed.status in setOf(TaskState.INTERRUPTED, TaskState.FAILED))
        checks.add(resumed.steps.size == c.steps.size)
        checks.add(prompt.contains(c.prompt))
        checks.add(prompt.contains("Do not begin the task again"))
        // The prompt shows the newest 12 steps; older ones are counted, not
        // silently dropped, so only shown results are required to appear.
        val shownFrom = maxOf(0, c.steps.size - 12)
        for ((i, s) in c.steps.withIndex()) {
            if (i < shownFrom) continue
            checks.add(prompt.contains(s.tool))
            if (s.ok && s.output.isNotBlank()) {
                val head = s.output.take(40)
                checks.add(prompt.contains(head))
            }
            if (!s.ok && s.error != null) checks.add(prompt.contains(s.error))
        }
        if (c.steps.size > 12) {
            checks.add(prompt.contains("${c.steps.size - 12} earlier step(s)"))
        }
        if (c.failWith != null) checks.add(prompt.contains(c.failWith))
        if (c.steps.isEmpty()) checks.add(prompt.contains("No tool step completed"))

        // Completing the resumed task retires the checkpoint.
        nextProcess.clear()
        checks.add(nextProcess.readInterrupted() == null)
        checks.all { it }
    } catch (e: Exception) {
        false
    }
}
