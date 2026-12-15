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
import host.vorv.llm.BrainFacts
import host.vorv.llm.BrainState
import host.vorv.llm.ModelRepository
import host.vorv.llm.provider.ProviderRegistry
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
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

/**
 * Code review finding 171: `selfDiagnoseOnBoot` gated on `BrainChoice.usable`
 * (mode + key + download) instead of the `BrainChoice.resolve` gate `send()`
 * uses, so a cloud key that had just been refused with 401/403/404 still
 * started a full boot-diagnosis task that could only fail.
 *
 * The test gives the provider a saved key, records a 401 on the last request,
 * and asks for a boot diagnosis. Old code starts it (returns true); the fix
 * refuses (returns false).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AgentViewModelBootGateTest {

    private val base: Context = ApplicationProvider.getApplicationContext()
    private val sandbox = SandboxContext(base, ROOT)

    private lateinit var db: VorvDatabase
    private lateinit var secrets: SecretsStore
    private lateinit var vm: AgentViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        WorkManagerTestInitHelper.initializeTestWorkManager(base)
        db = Room.inMemoryDatabaseBuilder(base, VorvDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val prefs = VorvPrefs(sandbox)
        secrets = SecretsStore(
            base,
            base.getSharedPreferences("boot-gate-test-secrets", Context.MODE_PRIVATE),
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

    @Test
    fun `a hard-failing cloud key does not start a boot diagnosis`() = runBlocking {
        BrainState.update {
            it.copy(
                lastProbe = BrainFacts.Exchange(
                    url = "https://integrate.api.nvidia.com/v1/chat/completions",
                    model = "nvidia/nemotron-3-ultra-550b-a55b",
                    authorizationSent = true,
                    code = 401,
                    body = """{"error":"invalid api key"}""",
                ),
            )
        }
        secrets.setProviderKey(ProviderRegistry.DEFAULT_ID, "sk-test")
        withTimeout(10_000) { vm.state.first { it.hasApiKey } }

        val started = vm.selfDiagnoseOnBoot(
            hasJavaReport = true,
            bootTrace = "trace",
            previousBootCrashed = true,
        )

        assertFalse(
            "a key the provider refused cannot answer, so a boot diagnosis on it can only fail",
            started,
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
        val ROOT: File = Files.createTempDirectory("vorv-boot-gate").toFile()
    }
}
