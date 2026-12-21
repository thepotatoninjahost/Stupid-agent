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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Order 10: STOP's plain "did not stop" sentence must not depend on the shared
 * IO pool having a free thread. When a task ignores cancellation and the IO
 * pool is saturated, a watchdog queued on Dispatchers.IO never runs, so the
 * owner is left with silence. This pins the dedicated watchdog.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AgentStopWatchdogTest {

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
            base.getSharedPreferences("stop-watchdog-10-secrets", Context.MODE_PRIVATE),
        )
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
    fun `stop still says the task did not stop when the shared IO pool is full`() {
        vm = AgentViewModel(db, prefs, secrets, ModelRepository(sandbox), sandbox)
        val blockers = 80
        val blockedThreads = 64
        val started = CountDownLatch(blockedThreads)
        val release = CountDownLatch(1)
        val jobs = (1..blockers).map {
            vm.viewModelScope.launch(Dispatchers.IO) {
                started.countDown()
                release.await()
            }
        }
        assertTrue("could not fill the IO pool for the test", started.await(8, TimeUnit.SECONDS))

        val releaseHung = CompletableDeferred<Unit>()
        val hungStarted = CompletableDeferred<Unit>()
        val hung = vm.viewModelScope.launch(Dispatchers.Default) {
            withContext(NonCancellable) {
                hungStarted.complete(Unit)
                releaseHung.await()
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
            val deadline = System.currentTimeMillis() + 6_000
            var told = false
            while (System.currentTimeMillis() < deadline) {
                if (vm.state.value.messages.any { it.content.contains("did not stop", ignoreCase = true) }) {
                    told = true
                    break
                }
                Thread.sleep(20)
            }
            assertTrue("Stop stayed silent while the task kept running and IO was saturated", told)
        } finally {
            release.countDown()
            releaseHung.complete(Unit)
            jobs.forEach { it.cancel() }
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
        val ROOT: File = Files.createTempDirectory("vorv-stop-watchdog").toFile()
    }
}
