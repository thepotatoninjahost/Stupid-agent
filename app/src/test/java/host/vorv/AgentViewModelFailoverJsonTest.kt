package host.vorv

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import com.google.gson.JsonParser
import host.vorv.data.SecretsStore
import host.vorv.data.VorvDatabase
import host.vorv.data.VorvPrefs
import host.vorv.llm.ModelRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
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
 * Code review finding 174: `recordProviderFailover` built detailsJson by hand
 * with only `"` replaced, so a reason containing a backslash, newline or
 * control character produced invalid JSON in the episode log.
 *
 * The production method is private and has no public caller a JVM can drive
 * with a chosen reason; reflection reaches the same method the app uses. The
 * episode is read back from the real database and parsed as JSON.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AgentViewModelFailoverJsonTest {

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
            base.getSharedPreferences("failover-json-test-secrets", Context.MODE_PRIVATE),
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
    fun `a failover reason with quotes backslashes and newlines is valid JSON`() = runBlocking {
        val reason = "HTTP 401: \"bad\" key at C:\\keys\\vorv\nsecond line"
        val record = AgentViewModel::class.java.getDeclaredMethod(
            "recordProviderFailover",
            String::class.java,
            String::class.java,
        )
        record.isAccessible = true
        record.invoke(vm, "backup provider", reason)

        val episode = withTimeout(10_000) {
            while (true) {
                val found = db.episodeDao().observeRecent(50).first()
                    .firstOrNull { it.kind == "fallback" }
                if (found != null) return@withTimeout found
                delay(20)
            }
            @Suppress("UNREACHABLE_CODE")
            error("unreachable")
        }

        val json = JsonParser.parseString(episode.detailsJson).asJsonObject
        assertEquals("backup provider", json["answered_by"].asString)
        assertEquals(reason.take(300), json["reason"].asString)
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
        val ROOT: File = Files.createTempDirectory("vorv-failover-json").toFile()
    }
}
