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
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

/**
 * Code review finding 168: `brainFacts` reported `choice.approxBytes` as the
 * bytes on disk, so Brain health showed a measured-looking number that was
 * never measured (`approxBytes` is documented "For UI display only").
 *
 * This calls the real production decision with a ready model and no
 * measurement. It must say zero; the old code says 5,313,356,096 — the
 * catalogue figure — and this test fails there.
 *
 * `brainFacts` is private and has no public caller that a JVM can drive: the
 * only write of `localModelReady` comes from `ModelManager.isDownloaded`,
 * which initialises GenieX's arm64 native SDK and cannot run in a JVM. The
 * private call is therefore reached by reflection, which the old code also has,
 * so this test compiles and fails there rather than failing to compile.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AgentViewModelLocalBytesTest {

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
            base.getSharedPreferences("local-bytes-test-secrets", Context.MODE_PRIVATE),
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
    fun `a ready model with nothing measured must not report the catalogue size`() {
        val facts = factsFor(AgentState(localModelReady = true, selectedModelId = ModelChoice.OMNICODER9B.id))

        assertEquals(
            "localBytes is disk usage, not the catalogue's approximate figure",
            0L,
            facts.localBytes,
        )
        assertEquals(
            "the catalogue figure is still allowed as the expected size",
            ModelChoice.OMNICODER9B.approxBytes,
            facts.localExpectedBytes,
        )
    }

    private fun factsFor(state: AgentState): BrainFacts {
        val method = AgentViewModel::class.java
            .getDeclaredMethod("brainFacts", AgentState::class.java)
        method.isAccessible = true
        return method.invoke(vm, state) as BrainFacts
    }

    /** Its boot work writes files, so it gets a private sandbox like #167's test. */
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
        val ROOT: File = Files.createTempDirectory("vorv-local-bytes").toFile()
    }
}
