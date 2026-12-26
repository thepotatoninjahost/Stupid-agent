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
import host.vorv.llm.EngineRepository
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
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

/**
 * 0.9.54 real-screen fault: switching a preset (originally SambaNova, now a
 * shipped door such as Groq) -> Custom overwrote the custom URL and model;
 * switching back lost them. Presets and the custom endpoint have separate
 * remembered routes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ProviderSwitchStateTest {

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
            base.getSharedPreferences("provider-switch-test-secrets-${System.nanoTime()}", Context.MODE_PRIVATE),
        )
        vm = AgentViewModel(db, prefs, secrets, EngineRepository(), sandbox)
    }

    @After
    fun tearDown() {
        vm.viewModelScope.cancel()
        runBlocking { vm.viewModelScope.coroutineContext[Job]?.join() }
        db.close()
        Dispatchers.resetMain()
    }

    @Test
    fun `switching to a preset and back restores the custom address and model`() = runBlocking {
        val url = "https://fake.vorv.test:8443/v1"
        val model = "fake-vorv-1"
        withTimeout(10_000) { vm.state.first { it.providerId == "nvidia" } }

        vm.selectProvider("custom")
        withTimeout(10_000) { vm.state.first { it.providerId == "custom" } }

        vm.setCloudProvider(url, model)
        withTimeout(10_000) {
            vm.state.first { it.cloudBaseUrl == url && it.cloudCustomModel == model }
        }

        vm.selectProvider("groq")
        withTimeout(10_000) { vm.state.first { it.providerId == "groq" } }

        vm.selectProvider("custom")
        val restored = withTimeout(10_000) {
            vm.state.first {
                it.providerId == "custom" && it.cloudBaseUrl == url && it.cloudCustomModel == model
            }
        }
        assertEquals(url, restored.cloudBaseUrl)
        assertEquals(model, restored.cloudCustomModel)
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
        val ROOT: File = Files.createTempDirectory("vorv-provider-switch").toFile()
    }
}
