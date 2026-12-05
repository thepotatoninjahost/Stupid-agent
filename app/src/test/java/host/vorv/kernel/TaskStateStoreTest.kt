package host.vorv.kernel

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * The checkpoint must survive the process, not just the ViewModel. Each test
 * uses a real directory under filesDir and a second store instance to stand in
 * for the next process.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class TaskStateStoreTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val dir = File(context.filesDir, "task_state_test")
    private val store = TaskStateStore(dir)

    private fun state() = TaskState(
        taskId = "task-1",
        prompt = "Build the release APK and report its size",
        startedAt = 100,
        updatedAt = 100,
    )

    @Test
    fun `a checkpoint is readable by the next process`() {
        assertTrue(store.checkpoint(state(), now = 200))
        assertTrue(File(dir, "current.json").isFile)

        val nextProcess = TaskStateStore(dir)
        val read = nextProcess.readCurrent()
        assertNotNull(read)
        assertEquals("task-1", read!!.taskId)
        assertEquals(TaskState.RUNNING, read.status)
        assertEquals(200, read.updatedAt)
    }

    @Test
    fun `a running checkpoint becomes the interrupted resume point at boot`() {
        store.checkpoint(state().copy(steps = listOf(TaskState.Step(1, "shell", true, "ok"))))
        val nextProcess = TaskStateStore(dir)

        val resumed = nextProcess.markBootInterrupted(now = 300)
        assertNotNull(resumed)
        assertEquals(TaskState.INTERRUPTED, resumed!!.status)
        assertEquals(1, resumed.steps.size)
        assertFalse("the running slot must not survive the boot move", File(dir, "current.json").exists())
        assertTrue(File(dir, "interrupted.json").isFile)

        // A second boot has nothing new to report.
        assertNull(nextProcess.markBootInterrupted(now = 400))
    }

    @Test
    fun `a successful task clears both slots`() {
        store.checkpoint(state())
        store.interrupt(state(), now = 200)
        assertTrue(File(dir, "interrupted.json").isFile)

        store.clear()
        assertNull(store.readCurrent())
        assertNull(store.readInterrupted())
    }

    @Test
    fun `a failed attempt stays resumable with its error`() {
        store.checkpoint(state())
        store.fail(state(), now = 200, lastAnswer = "Error: HTTP 500")
        val kept = TaskStateStore(dir).readInterrupted()
        assertEquals(TaskState.FAILED, kept!!.status)
        assertEquals("Error: HTTP 500", kept.lastAnswer)
        assertFalse(File(dir, "current.json").exists())
    }

    @Test
    fun `an unrelated failure does not erase the saved checkpoint`() {
        store.checkpoint(state())
        store.fail(state(), now = 200, lastAnswer = "Error: first")
        val other = state().copy(taskId = "task-2", prompt = "Something else entirely")
        store.checkpoint(other)
        store.fail(other, now = 300, lastAnswer = "Error: unrelated")

        val kept = TaskStateStore(dir).readInterrupted()
        assertEquals("task-1", kept!!.taskId)
        assertEquals("Error: first", kept.lastAnswer)
    }

    @Test
    fun `a resumed task may replace its own checkpoint`() {
        store.checkpoint(state())
        store.fail(state(), now = 200, lastAnswer = "Error: first")
        val resumed = state().copy(taskId = "task-2")
        store.checkpoint(resumed)
        store.fail(resumed, now = 300, lastAnswer = "Error: second", replaceExisting = true)

        val kept = TaskStateStore(dir).readInterrupted()
        assertEquals("task-2", kept!!.taskId)
        assertEquals("Error: second", kept.lastAnswer)
    }

    @Test
    fun `the atomic write leaves no temp file behind`() {
        store.checkpoint(state())
        assertFalse(File(dir, "current.json.tmp").exists())
    }

    @Test
    fun `a corrupt checkpoint is reported as absent and left for inspection`() {
        dir.mkdirs()
        val corrupt = File(dir, "current.json")
        corrupt.writeText("{not json")
        assertNull(TaskStateStore(dir).readCurrent())
        assertTrue("a corrupt file must not be deleted silently", corrupt.isFile)
    }
}
