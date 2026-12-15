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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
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

/**
 * Audit finding 16 (0.9.52): every app build the owner asks for must create a
 * task row so the Tasks tab can show it, and the row must end honestly
 * (failed when no model key is saved, never left in_progress or completed).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AppBuildTaskRowTest {

    private val base: Context = ApplicationProvider.getApplicationContext()
    private val sandbox = SandboxContext(base, ROOT)
    private lateinit var db: VorvDatabase
    private lateinit var vm: AgentViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        WorkManagerTestInitHelper.initializeTestWorkManager(base)
        BrainState.resetForTest()
        db = Room.inMemoryDatabaseBuilder(base, VorvDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val prefs = VorvPrefs(sandbox)
        val secrets = SecretsStore(
            base,
            base.getSharedPreferences("app-build-task-row-secrets", Context.MODE_PRIVATE),
        )
        vm = AgentViewModel(db, prefs, secrets, ModelRepository(sandbox), sandbox)
    }

    @After
    fun tearDown() {
        if (::vm.isInitialized) {
            vm.viewModelScope.cancel()
            runBlocking {
                withTimeout(3_000) {
                    vm.viewModelScope.coroutineContext[kotlinx.coroutines.Job]?.join()
                }
            }
        }
        db.close()
        Dispatchers.resetMain()
        BrainState.resetForTest()
    }

    private fun await(what: String, timeoutMs: Long = 4_000, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(20)
        }
        return condition()
    }

    @Test
    fun `an app build request creates a task row that ends honestly`() {
        val prompt = "Build me an app called Notes with three screens"
        val method = AgentViewModel::class.java.getDeclaredMethod("startAppJob", String::class.java)
        method.isAccessible = true
        method.invoke(vm, prompt)

        val appeared = await("the app build appears in the task table") {
            runBlocking { db.taskDao().observeRecent(50).first().any { it.prompt == prompt } }
        }
        assertTrue("no AgentTask row was created for the app build", appeared)

        val settled = await("the app build task row ends") {
            val row = runBlocking { db.taskDao().observeRecent(50).first().firstOrNull { it.prompt == prompt } }
            row != null && row.status != "in_progress" && row.status != "queued"
        }
        assertTrue("the app build task row stayed in_progress", settled)

        val row = runBlocking { db.taskDao().observeRecent(50).first().first { it.prompt == prompt } }
        assertTrue(
            "no model key is saved, so the row must end failed, not completed (was ${row.status})",
            row.status == "failed",
        )
        assertTrue("the failed row must say why: ${row.error}", row.error.orEmpty().contains("key", ignoreCase = true))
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
        val ROOT: File = Files.createTempDirectory("vorv-app-task-row").toFile()
    }
}
