package host.vorv.reason

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import host.vorv.AgentViewModel
import host.vorv.data.SecretsStore
import host.vorv.data.VorvDatabase
import host.vorv.data.VorvPrefs
import host.vorv.data.entity.KnowledgeEntry
import host.vorv.llm.EngineRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.util.UUID

/**
 * The prompt-build path of the flat-memory bridge (docs/PLAN-REASONING-CORE.md §7).
 *
 * `buildPromptWithContext` can be reached without `send()` having synced — a
 * resume, a local-engine prompt, a prompt built for the knowledge web. The
 * reasoning section must still carry the facts the flat table holds, or the
 * model is asked about something the truth layer already knows.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class FlatMemoryPromptPathTest {

    private val base: Context = ApplicationProvider.getApplicationContext()
    private val sandbox = SandboxContext(base, ROOT)
    private lateinit var db: VorvDatabase

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        WorkManagerTestInitHelper.initializeTestWorkManager(base)
        db = Room.inMemoryDatabaseBuilder(base, VorvDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
        Dispatchers.resetMain()
    }

    private suspend fun put(content: String, topic: String = "bench") {
        val id = UUID.randomUUID().toString()
        db.knowledgeDao().upsert(
            KnowledgeEntry(
                id = id,
                ts = System.currentTimeMillis(),
                topic = topic,
                content = content,
                source = "memory_write",
                citationType = "memory",
                citationRef = id,
                confidence = 0.9f,
            ),
        )
    }

    private fun viewModel(): AgentViewModel {
        val prefs = VorvPrefs(sandbox)
        val secrets = SecretsStore(
            base,
            base.getSharedPreferences("flat-prompt-test-secrets-${System.nanoTime()}", Context.MODE_PRIVATE),
        )
        val vm = AgentViewModel(db, prefs, secrets, EngineRepository(), sandbox)
        // Only the prompt builder is under test. Stop the boot collectors
        // before they touch the arm64 GenieX SDK, which has no JVM library.
        vm.viewModelScope.cancel()
        return vm
    }

    private fun close(vm: AgentViewModel) {
        vm.viewModelScope.cancel()
        runBlocking { vm.viewModelScope.coroutineContext[Job]?.join() }
    }

    @Test
    fun `a flat memory fact reaches the reasoning section of the real prompt`() = runBlocking {
        put("The spare key is in the red drawer.")
        val vm = viewModel()
        try {
            val prompt = vm.buildPromptWithContext("Where is the spare key?", localEngine = false)
            val section = reasoningSection(prompt)
            assertTrue(
                "the reasoning section must exist:\n$prompt",
                section.isNotEmpty(),
            )
            assertTrue(
                "the reasoning section must carry the stored fact:\n$section",
                section.contains("spare key") && section.contains("red drawer"),
            )
        } finally {
            close(vm)
        }
    }

    @Test
    fun `a forgotten flat fact leaves the reasoning section`() = runBlocking {
        val id = UUID.randomUUID().toString()
        db.knowledgeDao().upsert(
            KnowledgeEntry(
                id = id,
                ts = System.currentTimeMillis(),
                topic = "bench",
                content = "The spare key is in the red drawer.",
                source = "memory_write",
                citationType = "memory",
                citationRef = id,
                confidence = 0.9f,
            ),
        )
        db.knowledgeDao().forget(id, System.currentTimeMillis())
        val vm = viewModel()
        try {
            val prompt = vm.buildPromptWithContext("Where is the spare key?", localEngine = false)
            assertTrue(
                "a forgotten fact must not answer from the truth layer:\n$prompt",
                !reasoningSection(prompt).contains("red drawer"),
            )
        } finally {
            close(vm)
        }
    }

    /**
     * The reasoning section of the prompt, and nothing else.
     *
     * The knowledge web also carries a stored fact into the prompt, so an
     * assertion on the whole prompt cannot tell the truth layer from the
     * associative one. This is the section the bridge fills.
     */
    private fun reasoningSection(prompt: String): String {
        val marker = "[Reasoning core"
        val start = prompt.indexOf(marker)
        if (start < 0) return ""
        val end = prompt.indexOf("\n[", start + 1)
        return if (end < 0) prompt.substring(start) else prompt.substring(start, end)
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
        val ROOT: File = Files.createTempDirectory("vorv-flat-prompt").toFile()
    }
}
