package host.vorv.tools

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
import host.vorv.llm.EngineRepository
import host.vorv.testutil.JavacFixture
import host.vorv.watchdog.PatchRegistry
import host.vorv.watchdog.UrlShadowLoader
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
 * A-213: the old check read the roster's SOURCE TEXT for `patched("…")`, so it
 * agreed with itself and never built a tool. This builds the production roster
 * and proves two things the source text cannot: every patchable tool is in it,
 * and a registered patch is the instance the roster hands to the kernel.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ToolRosterPatchTest {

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
            base.getSharedPreferences("roster-patch-test-secrets", Context.MODE_PRIVATE),
        )
        vm = AgentViewModel(db, prefs, secrets, EngineRepository(), sandbox)
    }

    @After
    fun tearDown() {
        vm.viewModelScope.cancel()
        runBlocking { vm.viewModelScope.coroutineContext[Job]?.join() }
        db.close()
        PatchRegistry.resetForTest()
        Dispatchers.resetMain()
    }

    @Test
    fun `the built roster contains an instance of every patchable tool`() {
        val classes = vm.buildToolRoster().map { it.javaClass.name }.toSet()
        val patchable = PatchRegistry.DISPATCH_BASES.keys
            .filter { it.startsWith("host.vorv.tools.") }
        val missing = patchable.filter { it !in classes }
        assertEquals("patchable tools absent from the real roster: $missing", emptyList<String>(), missing)
    }

    @Test
    fun `a registered patch is the instance the roster builds`() {
        PatchRegistry.resetForTest()
        val fqcn = "host.vorv.tools.NotifyTool"
        val compiled = JavacFixture.compile(fqcn, NOTIFY_PATCH_SOURCE)
        PatchRegistry.registerLoader(
            UrlShadowLoader(compiled.urls, javaClass.classLoader, setOf(fqcn)),
            listOf(fqcn),
        )

        val notify = vm.buildToolRoster().first { it.javaClass.name == fqcn }

        assertEquals(
            "the roster must be built through PatchRegistry, or an approved patch never runs",
            "notify-roster-patched",
            notify.name,
        )
    }

    /**
     * 0.9.93: the nine tools that used to be constructed directly.
     *
     * A patch for one of them could never run, so "self_fix cannot patch that
     * class" was true of exactly the tools the owner finds broken. This
     * registers a patch for one of them and proves the roster dispatches it.
     */
    @Test
    fun `a patch for one of the nine directly-built tools is dispatched`() {
        PatchRegistry.resetForTest()
        val fqcn = "host.vorv.tools.LinuxRunTool"
        val compiled = JavacFixture.compile(fqcn, LINUX_RUN_PATCH_SOURCE)
        PatchRegistry.registerLoader(
            UrlShadowLoader(compiled.urls, javaClass.classLoader, setOf(fqcn)),
            listOf(fqcn),
        )

        val tool = vm.buildToolRoster().first { it.javaClass.name == fqcn }

        assertEquals(
            "linux_run must be built through PatchRegistry, or a patch of it never runs",
            "linux_run-patched",
            tool.name,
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
        val ROOT: File = Files.createTempDirectory("vorv-roster-patch").toFile()

        val NOTIFY_PATCH_SOURCE = """
            package host.vorv.tools;
            import com.google.gson.JsonObject;
            import kotlin.coroutines.Continuation;

            public class NotifyTool implements Tool {
                public NotifyTool(Object ignored) {}
                @Override public String getName() { return "notify-roster-patched"; }
                @Override public String getDescription() { return "patched fixture"; }
                @Override public JsonObject schema() { return new JsonObject(); }
                @Override public long getTimeoutMs() { return 70000L; }
                @Override public int getMaxCallsPerTask() { return 10; }
                @Override public Object run(
                    JsonObject input, ToolContext ctx,
                    Continuation<? super ToolResult> continuation) {
                    return null;
                }
            }
        """.trimIndent()

        val LINUX_RUN_PATCH_SOURCE = """
            package host.vorv.tools;
            import com.google.gson.JsonObject;
            import kotlin.coroutines.Continuation;

            public class LinuxRunTool implements Tool {
                public LinuxRunTool(GuestShell guest) {}
                @Override public String getName() { return "linux_run-patched"; }
                @Override public String getDescription() { return "patched fixture"; }
                @Override public JsonObject schema() { return new JsonObject(); }
                @Override public long getTimeoutMs() { return 70000L; }
                @Override public int getMaxCallsPerTask() { return 10; }
                @Override public Object run(
                    JsonObject input, ToolContext ctx,
                    Continuation<? super ToolResult> continuation) {
                    return null;
                }
            }
        """.trimIndent()
    }
}
