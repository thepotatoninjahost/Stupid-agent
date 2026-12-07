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
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

/**
 * Code review finding 167: `setLocalModel` saved the chosen id BEFORE
 * `swapModel`. A refusal — a task is running — then left the saved selection
 * pointing at a model that was never loaded, and the next send built from it.
 *
 * This exercises the real ViewModel and the real repository. The repository
 * refuses through its own [ModelRepository.markBusy] gate, so the refusal is
 * the production one, not a double. The saved id is the real DataStore
 * preference.
 *
 * The ViewModel's boot work writes files, so it is given a context whose
 * writable directories (including the DataStore file) live in a private
 * sandbox: the app's own files, which other tests use, are never touched.
 *
 * Only the refused swap is exercised. An allowed swap runs on into
 * ModelManager.isDownloaded, which initialises the native GenieX model SDK;
 * that library does not run in a JVM unit test, so a successful swap cannot be
 * completed here. The refusal is the case that shows the order: if the save
 * came first, the saved id would have moved before the repository refused.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AgentViewModelLocalModelTest {

    private val base: Context = ApplicationProvider.getApplicationContext()
    private val sandbox = SandboxContext(base, ROOT)

    private lateinit var db: VorvDatabase
    private lateinit var prefs: VorvPrefs
    private lateinit var repository: ModelRepository
    private lateinit var vm: AgentViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        WorkManagerTestInitHelper.initializeTestWorkManager(base)
        db = Room.inMemoryDatabaseBuilder(base, VorvDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        prefs = VorvPrefs(sandbox)
        val secrets = SecretsStore(
            base,
            base.getSharedPreferences("local-model-test-secrets", Context.MODE_PRIVATE),
        )
        repository = ModelRepository(sandbox)
        vm = AgentViewModel(db, prefs, secrets, repository, sandbox)
    }

    @After
    fun tearDown() {
        // cancel() only asks: the boot coroutines must actually be finished
        // before the database closes, or they keep running into later tests.
        vm.viewModelScope.cancel()
        runBlocking { vm.viewModelScope.coroutineContext[Job]?.join() }
        db.close()
        Dispatchers.resetMain()
    }

    /**
     * The claim: the swap is attempted first, so a refusal means no save. The
     * id passed is one this build does not serve, which ModelChoice maps to the
     * one built-in model — the raw id is still what setLocalModelId stores, so
     * "was it saved" is visible.
     */
    @Test
    fun `a refused swap leaves the saved model unchanged`() = runBlocking {
        prefs.setLocalModelId(SELECTED)
        repository.markBusy(true)

        vm.setLocalModel(OTHER)

        withTimeout(10_000) {
            vm.state.first { it.setupError?.contains("A task is running") == true }
        }
        assertEquals(
            "a refused swap must not move the saved model: the old code saved first",
            SELECTED,
            prefs.localModelId.first(),
        )
    }

    /**
     * A context whose writable directories point into one private folder, and
     * which is its own application context so DataStore's file lands there.
     * Everything else — package manager, system services, assets — is the real
     * application.
     */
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
        const val SELECTED = "omnicoder9b"
        const val OTHER = "a-model-from-an-older-build"

        /** One folder per test class: the DataStore delegate caches its file. */
        val ROOT: File = Files.createTempDirectory("vorv-local-model").toFile()
    }
}
