package host.vorv

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import host.vorv.data.SecretsStore
import host.vorv.data.VorvDatabase
import host.vorv.data.VorvPrefs
import host.vorv.data.entity.AgentTask
import host.vorv.data.entity.TrainingRunEntity
import host.vorv.llm.BrainState
import host.vorv.llm.ModelRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

/**
 * 0.9.48 faults seen on the Galaxy S25:
 * - Brain Refresh re-read a stale "running" row and showed no change.
 * - a dead process left its task row IN_PROGRESS forever.
 * - a task whose coroutine ignores cancellation never plainly said stop failed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AgentFaults0948Test {

    private val base: Context = ApplicationProvider.getApplicationContext()
    private val sandbox = SandboxContext(base, ROOT)

    private lateinit var db: VorvDatabase
    private lateinit var prefs: VorvPrefs
    private lateinit var secrets: SecretsStore
    private lateinit var vm: AgentViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        WorkManagerTestInitHelper.initializeTestWorkManager(base)
        BrainState.resetForTest()
        db = Room.inMemoryDatabaseBuilder(base, VorvDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        prefs = VorvPrefs(sandbox)
        secrets = SecretsStore(
            base,
            base.getSharedPreferences("agent-faults-0948-secrets", Context.MODE_PRIVATE),
        )
    }

    private fun launchVm() {
        vm = AgentViewModel(db, prefs, secrets, ModelRepository(sandbox), sandbox)
    }

    private fun await(what: String, timeoutMs: Long = 4_000, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(20)
        }
        return condition()
    }

    @After
    fun tearDown() {
        if (::vm.isInitialized) {
            vm.viewModelScope.cancel()
            runBlocking { withTimeout(3_000) { vm.viewModelScope.coroutineContext[kotlinx.coroutines.Job]?.join() } }
        }
        db.close()
        Dispatchers.resetMain()
        BrainState.resetForTest()
    }

    @Test
    fun `refresh turns a dead worker's running row into a failed row`() {
        val id = runBlocking {
            db.trainingRunDao().insert(
                TrainingRunEntity(
                    startedAt = System.currentTimeMillis() - 60_000,
                    state = "running",
                    rung = "",
                    corpusRows = 12,
                    message = "Training started.",
                ),
            )
        }
        launchVm()

        vm.refreshBrain()
        val shown = await("refresh shows the run") {
            vm.state.value.brain?.runs?.any { it.id == id } == true
        }
        assertTrue("the refresh never produced the run row", shown)
        val run = vm.state.value.brain!!.runs.first { it.id == id }
        assertEquals(
            "no worker is running this row, so Refresh must not keep showing RUNNING",
            "failed",
            run.state,
        )
        assertFalse("brainBusy must follow the active worker, not the stale row", vm.state.value.brainBusy)
        assertTrue("the row must explain why it stopped", run.message.contains("no worker", ignoreCase = true))
    }

    @Test
    fun `a task row left in progress by a dead process is failed at startup`() {
        val id = "stale-in-progress"
        runBlocking {
            db.taskDao().insert(
                AgentTask(
                    id = id,
                    prompt = "why did you crash?",
                    status = "in_progress",
                    createdAt = System.currentTimeMillis() - 60_000,
                    startedAt = System.currentTimeMillis() - 60_000,
                    iterations = 23,
                ),
            )
        }
        launchVm()

        val settled = await("startup fails the stale in_progress row") {
            runBlocking { db.taskDao().get(id)?.status == "failed" }
        }
        assertTrue("the stale IN_PROGRESS task was left looking active", settled)
        val row = runBlocking { db.taskDao().get(id)!! }
        assertTrue("the row must say it is not running", row.error?.contains("not running", ignoreCase = true) == true)
    }

    @Test
    fun `startup cleanup does not fail a task started by this process`() {
        val cutoff = 1_000_000L
        val oldId = "old-task"
        val liveId = "live-task"
        runBlocking {
            db.taskDao().insert(
                AgentTask(id = oldId, prompt = "old", status = "in_progress", startedAt = cutoff - 100),
            )
            db.taskDao().insert(
                AgentTask(id = liveId, prompt = "live", status = "in_progress", startedAt = cutoff + 100),
            )
            db.taskDao().failRunningBefore(cutoff, "not running now")
        }
        assertEquals("failed", runBlocking { db.taskDao().get(oldId)!!.status })
        assertEquals(
            "a task started in this process must stay active",
            "in_progress",
            runBlocking { db.taskDao().get(liveId)!!.status },
        )
    }

    @Test
    fun `stop plainly says when the task did not stop`() {
        launchVm()
        val release = CompletableDeferred<Unit>()
        val hungStarted = CompletableDeferred<Unit>()
        val hung = vm.viewModelScope.launch(Dispatchers.Default) {
            withContext(NonCancellable) {
                hungStarted.complete(Unit)
                release.await()
            }
        }
        // Under full-suite load the Default dispatcher can start this coroutine
        // late. STOP must be called only after it is inside NonCancellable, or
        // cancelling it before it starts is a clean stop and rightly says nothing.
        runBlocking { withTimeout(8_000) { hungStarted.await() } }
        val field = AgentViewModel::class.java.getDeclaredField("currentTaskJob")
        field.isAccessible = true
        field.set(vm, hung)
        try {
            vm.stopCurrentTask()
            val told = await(
                "a stop that cannot finish must say so",
                timeoutMs = 8_000,
            ) {
                vm.state.value.messages.any { it.content.contains("did not stop", ignoreCase = true) }
            }
            assertTrue("Stop stayed silent while the task kept running", told)
        } finally {
            release.complete(Unit)
            runBlocking { withTimeout(2_000) { hung.join() } }
        }
    }

    private class SandboxContext(base: Context, private val root: File) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = dir("files")
        override fun getNoBackupFilesDir(): File = dir("no_backup")
        override fun getCacheDir(): File = dir("cache")
        override fun getDir(name: String, mode: Int): File = dir("app_$name")
        override fun getDatabasePath(name: String): File = dir("databases").resolve(name)
        private fun dir(name: String): File = File(root, name).apply { mkdirs() }
    }

    private companion object {
        val ROOT: File = Files.createTempDirectory("vorv-0948-faults").toFile()
    }
}
