package host.vorv

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import com.google.gson.JsonObject
import host.vorv.data.SecretsStore
import host.vorv.data.VorvDatabase
import host.vorv.data.VorvPrefs
import host.vorv.llm.ModelRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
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
 * Old review finding 203: a failed "Teach Vorv" write was invisible, so the
 * screen could clear the typed fields with no success and no error.
 *
 * The result fields are read by name so this test compiles and fails on the
 * old code (where the fields did not exist).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MemoryTeachFeedbackTest {

    private val base: Context = ApplicationProvider.getApplicationContext()
    private val sandbox = SandboxContext(base, ROOT)
    private lateinit var db: VorvDatabase
    private lateinit var vm: AgentViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        WorkManagerTestInitHelper.initializeTestWorkManager(base)
        db = Room.inMemoryDatabaseBuilder(base, VorvDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val prefs = VorvPrefs(sandbox)
        val secrets = SecretsStore(
            base,
            base.getSharedPreferences("teach-feedback-test-${System.nanoTime()}", Context.MODE_PRIVATE),
        )
        vm = AgentViewModel(db, prefs, secrets, ModelRepository(sandbox), sandbox)
    }

    @After
    fun tearDown() {
        vm.viewModelScope.cancel()
        runBlocking { vm.viewModelScope.coroutineContext[Job]?.join() }
        db.close()
        Dispatchers.resetMain()
    }

    private fun getter(name: String) =
        AgentState::class.java.methods.firstOrNull { it.name == name }
            ?: error("AgentState has no $name result field")

    private suspend fun awaitAttempt(attempt: Int): AgentState {
        val getAttempt = getter("getTeachAttempt")
        return withTimeout(8_000) { vm.state.first { getAttempt.invoke(it) as Int >= attempt } }
    }

    @Test
    fun `a successful teach reports success so the screen can clear`() = runBlocking {
        vm.teach("editor", "The owner prefers Vim.")
        val state = awaitAttempt(1)
        assertTrue("success must be reported: ${getter("getTeachNote").invoke(state)}", getter("getTeachOk").invoke(state) == true)
        assertTrue(getter("getTeachNote").invoke(state).toString().contains("Saved"))
    }

    private fun installFailingMemoryWrite() {
        val failing = object : host.vorv.tools.Tool {
            override val name = "memory_write"
            override val description = "Failing test tool"
            override fun schema() = JsonObject()
            override suspend fun run(
                input: JsonObject,
                ctx: host.vorv.tools.ToolContext,
            ) = host.vorv.tools.ToolResult(
                ok = false, output = "", durationMs = 0, error = "simulated disk full",
            )
        }
        val field = AgentViewModel::class.java.getDeclaredField("tools")
        field.isAccessible = true
        field.set(vm, listOf(failing))
    }

    @Test
    fun `a failed teach reports the failure and never says it succeeded`() = runBlocking {
        installFailingMemoryWrite()
        vm.teach("editor", "The owner prefers Vim.")
        val state = awaitAttempt(1)
        assertTrue("failure must be reported", getter("getTeachOk").invoke(state) == false)
        assertFalse("the failure must be explained", getter("getTeachNote").invoke(state).toString().isBlank())
        assertTrue(
            "the note must say it could not save and why: ${getter("getTeachNote").invoke(state)}",
            getter("getTeachNote").invoke(state).toString().contains("Could not save", ignoreCase = true) &&
                getter("getTeachNote").invoke(state).toString().contains("simulated disk full"),
        )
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
        val ROOT: File = Files.createTempDirectory("vorv-teach-feedback").toFile()
    }
}
