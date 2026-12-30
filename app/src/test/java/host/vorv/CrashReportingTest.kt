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
import host.vorv.healer.CrashFacts
import host.vorv.llm.BrainState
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
 * Problem 1 (2026-12-29, owner's screenshots): Vorv crashed and did not report
 * it. The task that was running was failed with one fixed sentence naming no
 * cause and pointing at no evidence, and "why did you crash?" could not be
 * answered at all.
 *
 * These tests pin the behaviour the owner asked for, at the level he saw it:
 * - the failed task row says what happened and where the report is;
 * - the model's own prompt carries the crash, so it can answer from evidence;
 * - when no engine is available to do the diagnosis, the crash is still said
 *   out loud in the chat instead of being swallowed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CrashReportingTest {

    private val base: Context = ApplicationProvider.getApplicationContext()
    private val sandbox = SandboxContext(base, ROOT)

    private lateinit var db: VorvDatabase
    private lateinit var prefs: VorvPrefs
    private lateinit var secrets: SecretsStore
    private var vm: AgentViewModel? = null

    private val crashed = CrashFacts(
        previousSessionCrashed = true,
        detail = "Android's exit history says CRASH (uncaught Java exception)",
    )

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
            base.getSharedPreferences("crash-reporting-test-secrets", Context.MODE_PRIVATE),
        )
    }

    private fun launchVm(facts: CrashFacts?) {
        vm = AgentViewModel(
            db = db,
            prefs = prefs,
            secrets = secrets,
            engineRepository = EngineRepository(),
            appContext = sandbox,
            crashFactsProvider = { facts },
        )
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
        vm?.let {
            it.viewModelScope.cancel()
            runBlocking { withTimeout(3_000) { it.viewModelScope.coroutineContext[Job]?.join() } }
        }
        db.close()
        Dispatchers.resetMain()
        BrainState.resetForTest()
    }

    @Test
    fun `the task killed by the crash says what happened and where the report is`() {
        val id = "crashed-task"
        runBlocking {
            db.taskDao().insert(
                AgentTask(
                    id = id,
                    prompt = "delete the folder",
                    status = "in_progress",
                    createdAt = System.currentTimeMillis() - 60_000,
                    startedAt = System.currentTimeMillis() - 60_000,
                ),
            )
        }
        launchVm(crashed)

        val settled = await("the crashed task is failed at startup") {
            runBlocking { db.taskDao().get(id)?.status == "failed" }
        }
        assertTrue("the task row was left looking active", settled)

        val error = runBlocking { db.taskDao().get(id)!!.error ?: "" }
        assertTrue(
            "the row must say it crashed: $error",
            error.contains("crashed"),
        )
        assertTrue(
            "the row must point at the report: $error",
            error.contains("crash_logs"),
        )
        assertFalse(
            "the old generic sentence must be gone: $error",
            error == "Vorv stopped before this task finished; it is not running now.",
        )
    }

    @Test
    fun `without crash facts the task row keeps the plain sentence`() {
        val id = "plain-task"
        runBlocking {
            db.taskDao().insert(
                AgentTask(
                    id = id,
                    prompt = "something",
                    status = "in_progress",
                    startedAt = System.currentTimeMillis() - 60_000,
                ),
            )
        }
        launchVm(null)

        val settled = await("the stale task is failed at startup") {
            runBlocking { db.taskDao().get(id)?.status == "failed" }
        }
        assertTrue(settled)
        val error = runBlocking { db.taskDao().get(id)!!.error ?: "" }
        assertTrue(
            "an ordinary end keeps the plain sentence: $error",
            error == "Vorv stopped before this task finished; it is not running now.",
        )
    }

    @Test
    fun `the model prompt carries the crash so it can answer from evidence`() = runBlocking {
        launchVm(crashed)
        val prompt = vm!!.buildPromptWithContext("why did you crash?")
        assertTrue(
            "the prompt must say the previous session crashed:\n$prompt",
            prompt.contains("previous session crashed"),
        )
        assertTrue(
            "the prompt must name where the report is:\n$prompt",
            prompt.contains("crash_logs"),
        )
    }

    @Test
    fun `the prompt carries no crash section when nothing happened`() = runBlocking {
        launchVm(null)
        val prompt = vm!!.buildPromptWithContext("hello")
        assertFalse(
            "an ordinary launch must not put a crash in the prompt:\n$prompt",
            prompt.contains("previous session crashed"),
        )
    }

    @Test
    fun `the crash is said out loud in the chat when no engine can diagnose it`() = runBlocking {
        // A provider that refuses the key: the engine cannot answer, so the
        // boot diagnosis cannot run — and nobody would report the crash. It
        // must still be reported.
        launchVm(crashed)
        makeEngineUnusable()
        val started = vm!!.selfDiagnoseOnBoot(
            hasJavaReport = false,
            bootTrace = "",
            previousBootCrashed = true,
            evidenceDetail = crashed.detail,
        )
        assertFalse("without a usable engine the diagnosis cannot start", started)

        val told = await("the crash is reported in the chat") {
            vm!!.state.value.messages.any { it.content.contains("crashed") }
        }
        assertTrue("the crash was swallowed: the chat says nothing about it", told)

        val notice = vm!!.state.value.messages.first { it.content.contains("crashed") }
        assertTrue(
            "the chat notice must point at the report: ${notice.content}",
            notice.content.contains("crash_logs"),
        )
        assertFalse(
            "a boot notice is not a turn the owner asked for",
            notice.learnable,
        )
    }

    @Test
    fun `no crash notice is posted when nothing happened`() = runBlocking {
        launchVm(null)
        makeEngineUnusable()
        vm!!.selfDiagnoseOnBoot(
            hasJavaReport = false,
            bootTrace = "",
            previousBootCrashed = false,
        )
        val said = vm!!.state.value.messages.any { it.content.contains("crashed") }
        assertFalse("an ordinary launch must not announce a crash", said)
        val pointed = vm!!.state.value.messages.any { it.content.contains("crash_logs") }
        assertFalse("an ordinary launch must not point at a crash report", pointed)
    }

    /**
     * A provider that refuses the key: the engine is present but cannot
     * answer, which is exactly the state the owner was in on 2026-12-29 (the
     * on-device model was failing and no cloud key could answer).
     */
    private suspend fun makeEngineUnusable() {
        BrainState.update {
            it.copy(
                lastProbe = host.vorv.llm.BrainFacts.Exchange(
                    url = "https://integrate.api.nvidia.com/v1/chat/completions",
                    model = "nvidia/nemotron-3-ultra-550b-a55b",
                    authorizationSent = true,
                    code = 401,
                    body = """{"error":"invalid api key"}""",
                ),
            )
        }
        secrets.setProviderKey(host.vorv.llm.provider.ProviderRegistry.DEFAULT_ID, "sk-test")
        // The key lives in a flow; wait until the ViewModel can see it, or
        // the gate is judged on "no key" instead of "a refused key".
        withTimeout(10_000) { vm!!.state.first { it.hasApiKey } }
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
        val ROOT: File = Files.createTempDirectory("vorv-crash-reporting").toFile()
    }
}
