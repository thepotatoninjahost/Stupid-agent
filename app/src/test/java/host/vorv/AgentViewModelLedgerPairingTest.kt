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
import host.vorv.data.entity.LearningRowEntity
import host.vorv.learn.LearningLedger
import host.vorv.llm.ModelRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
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
 * Code review finding 176: the learning ledger paired an assistant turn with
 * `lastUserText`, a field filled by a different IO coroutine and lost on every
 * restart. An answer whose own prompt is known — the task prompt that produced
 * it — could therefore be recorded with an empty or wrong input.
 *
 * The claim checked here: a persisted assistant turn that carries its prompt is
 * recorded with THAT prompt even though no user turn was seen in this process.
 * The prompt is set reflectively so this same file still compiles against the
 * old code, where [ChatMessage] has no field to carry it; there the row is
 * written with an empty input and the assertion fails.
 *
 * The whole task path (send → engine → kernel) needs a model, which does not
 * run in a JVM test, so the persistence method is invoked directly. That is
 * the method both versions have; only its pairing source changed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AgentViewModelLedgerPairingTest {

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
            base.getSharedPreferences("ledger-pairing-test-secrets", Context.MODE_PRIVATE),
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
    fun `an answer is recorded with the prompt it answered, without any earlier turn`() = runBlocking {
        val answer = ChatMessage(role = "assistant", content = "The answer is 42.", learnable = true)
        carryPrompt(answer, PROMPT)

        invokePersistChat(answer)

        val row: LearningRowEntity? = withTimeout(10_000) {
            var found: LearningRowEntity? = null
            while (found == null) {
                found = db.learningDao().all().firstOrNull {
                    it.kind == LearningLedger.Kind.CHAT_ASSISTANT.name
                }
                if (found == null) delay(25)
            }
            found
        }
        assertEquals(
            "the answer must be paired with the prompt it answered, not with process memory",
            PROMPT,
            row?.inputText,
        )
    }

    /**
     * The prompt travels on the message. Reflection keeps this file compiling
     * against the old [ChatMessage], which had no such field: there the call
     * does nothing and the old ambient pairing is exercised unchanged.
     */
    private fun carryPrompt(msg: ChatMessage, prompt: String) {
        val field = ChatMessage::class.java.declaredFields.firstOrNull { it.name == "replyTo" } ?: return
        field.isAccessible = true
        field.set(msg, prompt)
    }

    private fun invokePersistChat(msg: ChatMessage) {
        val method = AgentViewModel::class.java.getDeclaredMethod("persistChat", ChatMessage::class.java)
        method.isAccessible = true
        method.invoke(vm, msg)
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
        const val PROMPT = "what is the answer?"

        /** One folder per test class: the DataStore delegate caches its file. */
        val ROOT: File = Files.createTempDirectory("vorv-ledger-pairing").toFile()
    }
}
