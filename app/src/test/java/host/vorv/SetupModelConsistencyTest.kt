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
import host.vorv.llm.ModelChoice
import host.vorv.llm.ModelRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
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
 * Mr.Zedmin's phone has one NVIDIA key, OmniCoder-9B downloaded, and a saved
 * mode. Setup and the Chat header must name the same model that the next chat
 * request will actually use.
 *
 * The tests drive the real ViewModel `refresh`, which is the one place the
 * header, Brain health and Setup labels are produced from the same facts.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SetupModelConsistencyTest {

    private val base: Context = ApplicationProvider.getApplicationContext()
    private val sandbox = SandboxContext(base, ROOT)
    private val bigNvidia = "nvidia/nemotron-3-ultra-550b-a55b"
    private val smallNvidia = "nvidia/nemotron-3.5-bolt-e4b"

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
            base.getSharedPreferences("setup-model-consistency-secrets", Context.MODE_PRIVATE),
        )
        vm = AgentViewModel(db, prefs, secrets, ModelRepository(sandbox), sandbox)
    }

    @After
    fun tearDown() {
        vm.viewModelScope.cancel()
        runBlocking { vm.viewModelScope.coroutineContext[Job]?.join() }
        db.close()
        Dispatchers.resetMain()
        BrainState.resetForTest()
    }

    private fun refresh(state: AgentState): AgentState {
        val method = AgentViewModel::class.java.getDeclaredMethod(
            "refresh",
            AgentState::class.java,
            ModelChoice::class.java,
        )
        method.isAccessible = true
        return method.invoke(vm, state, ModelChoice.OMNICODER9B) as AgentState
    }

    @Test
    fun `a local worker does not share the screen with a cloud NVIDIA claim`() = runBlocking {
        prefs.setLlmMode("local")
        prefs.setCloudProviderId("nvidia")
        prefs.setCloudBaseUrl("https://integrate.api.nvidia.com/v1")
        prefs.setCloudCustomModel(smallNvidia)
        secrets.setProviderKey("nvidia", "nv-test-key")

        val state = AgentState(
            llmMode = "local",
            localModelReady = true,
            selectedModelId = "omnicoder9b",
            providerId = "nvidia",
            hasApiKey = true,
            cloudBaseUrl = "https://integrate.api.nvidia.com/v1",
            cloudCustomModel = smallNvidia,
        )
        val out = refresh(state)

        assertTrue(
            "the Chat header must name the phone model: ${out.currentLlmLabel}",
            out.currentLlmLabel.contains("OmniCoder-9B"),
        )
        assertFalse(
            "Setup must not say NVIDIA is in use while the phone model answers: ${out.cloudStatus}",
            out.cloudStatus.startsWith("Using NVIDIA") || out.cloudStatus.contains("nemotron"),
        )
        assertTrue(
            "Setup must name the phone model in use: ${out.cloudStatus}",
            out.cloudStatus.contains("OmniCoder-9B"),
        )
        assertTrue("the resolved mode must be local: ${out.resolvedMode}", out.resolvedMode == "local")
        assertTrue(
            "Setup's Active line must name the same phone model: ${out.engineSummary}",
            out.engineSummary.contains("OmniCoder-9B"),
        )
        assertFalse(
            "Setup's Active line must not name NVIDIA while the phone model answers: ${out.engineSummary}",
            out.engineSummary.contains("nemotron"),
        )
    }

    @Test
    fun `cloud mode with only an NVIDIA key names the big NVIDIA model, not the phone or a keyless model`() =
        runBlocking {
            prefs.setLlmMode("cloud")
            prefs.setCloudProviderId("openrouter")
            prefs.setCloudBaseUrl("")
            prefs.setCloudCustomModel("")
            secrets.setProviderKey("nvidia", "nv-test-key")

            val state = AgentState(
                llmMode = "cloud",
                localModelReady = true,
                selectedModelId = "omnicoder9b",
                providerId = "openrouter",
                hasApiKey = false,
                cloudBaseUrl = "",
                cloudCustomModel = "",
            )
            val out = refresh(state)

            assertTrue(
                "the next request and the labels must use the big NVIDIA model: ${out.currentLlmLabel}",
                out.currentLlmLabel.contains(bigNvidia),
            )
            assertFalse(
                "a model with no OpenRouter key must not be named: ${out.currentLlmLabel}",
                out.currentLlmLabel.contains("openrouter/free"),
            )
            assertFalse(
                "the phone model must not take over while a keyed cloud model is available: ${out.currentLlmLabel}",
                out.currentLlmLabel.contains("OmniCoder"),
            )
            assertTrue(
                "Setup must name the same big NVIDIA model: ${out.cloudStatus}",
                out.cloudStatus.contains(bigNvidia),
            )
            assertTrue("the resolved mode must be cloud: ${out.resolvedMode}", out.resolvedMode == "cloud")
            assertTrue(
                "Setup's Active line must name the same big NVIDIA model: ${out.engineSummary}",
                out.engineSummary.contains(bigNvidia),
            )
            assertFalse(
                "Setup's Active line must not claim the phone model: ${out.engineSummary}",
                out.engineSummary.contains("OmniCoder"),
            )
        }

    @Test
    fun `an old saved small NVIDIA model is shown and used as the big model`() = runBlocking {
        prefs.setLlmMode("cloud")
        prefs.setCloudProviderId("nvidia")
        prefs.setCloudBaseUrl("https://integrate.api.nvidia.com/v1")
        prefs.setCloudCustomModel(smallNvidia)
        secrets.setProviderKey("nvidia", "nv-test-key")

        val state = AgentState(
            llmMode = "cloud",
            localModelReady = true,
            selectedModelId = "omnicoder9b",
            providerId = "nvidia",
            hasApiKey = true,
            cloudBaseUrl = "https://integrate.api.nvidia.com/v1",
            cloudCustomModel = smallNvidia,
        )
        val out = refresh(state)

        assertTrue(
            "header must name the big NVIDIA model: ${out.currentLlmLabel}",
            out.currentLlmLabel.contains(bigNvidia),
        )
        assertTrue(
            "Setup status must name the big NVIDIA model: ${out.cloudStatus}",
            out.cloudStatus.contains(bigNvidia),
        )
        assertTrue(
            "Setup Active line must name the big NVIDIA model: ${out.engineSummary}",
            out.engineSummary.contains(bigNvidia),
        )
        assertFalse(
            "the old small NVIDIA model must not be named: ${out.currentLlmLabel} / ${out.cloudStatus}",
            out.currentLlmLabel.contains(smallNvidia) || out.cloudStatus.contains(smallNvidia) ||
                out.engineSummary.contains(smallNvidia),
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
        val ROOT: File = Files.createTempDirectory("vorv-setup-model").toFile()
    }
}
