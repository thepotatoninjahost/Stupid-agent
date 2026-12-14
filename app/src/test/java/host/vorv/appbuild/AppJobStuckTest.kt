package host.vorv.appbuild

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import host.vorv.agent.ConsentDecision
import host.vorv.forge.PhoneBuilder
import host.vorv.tools.ToolContext
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

/**
 * A file that never compiles.
 *
 * The repair path must name the file, send its current text, and rewrite it
 * three times. Slice 2 then asked the owner. Slice 3 does not: app code writes
 * a known-good version of that file — the "different way" his rule asks for —
 * says so on the card, and builds again. The compile is the real payload
 * compiler, so this costs four real kotlinc runs.
 *
 * Not proved here: the takeover file on a phone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AppJobStuckTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private lateinit var assets: File
    private lateinit var work: File
    private lateinit var builder: PhoneBuilder

    private val planJson = """
        {"name":"Notes","slug":"stuck_notes","screens":[
          {"id":"home","title":"My notes"},
          {"id":"add","title":"New note"},
          {"id":"detail","title":"One note"},
          {"id":"extra_1","title":"About"}],
         "data_fields":["title","body"],"files":["Screens.kt"]}
    """.trimIndent()

    /** Not valid Kotlin: the closing parenthesis is missing. */
    private val broken = """
        package host.vorv.app

        object Screens {
            fun home( {
            }
        }
    """.trimIndent()

    @Before
    fun setUp() {
        val reason = JvmBuildEnv.skipReason()
        assumeTrue("real build tools are not on this machine: ${reason ?: ""}", reason == null)
        assets = requireNotNull(JvmBuildEnv.assetsRoot)
        work = Files.createTempDirectory("appjob-stuck").toFile()
        builder = PhoneBuilder(
            JvmBuildEnv.toolchain(),
            { path -> File(assets, path).inputStream() },
            Files.createTempDirectory("stuck-cache").toFile(),
            Files.createTempDirectory("stuck-sign").toFile(),
        )
    }

    @Test
    fun `a file that never compiles is rewritten three times then app code writes it`() = runBlocking {
        var builds = 0
        val repairs = mutableListOf<String>()
        val cards = mutableListOf<AppBuildCard>()
        val project = File(work, "projects/stuck_notes")

        val job = AppJob(
            context = context,
            projectsRoot = File(work, "projects"),
            sentence = "make me a notes app",
            keyFor = { "" },
            ctx = ToolContext(taskId = "stuck", iteration = 0, workspaceUri = null) { ConsentDecision.ALLOWED },
            onCard = { cards += it },
            model = { prompt ->
                when {
                    prompt.contains("Return ONLY this JSON shape") -> planJson
                    prompt.contains("did not compile") -> {
                        repairs += prompt
                        broken
                    }
                    else -> broken
                }
            },
            builder = { folder, id ->
                builds++
                builder.build(folder, "app", id)
            },
            tester = { _, _ -> AppJob.Tested(false, "not run on a phone by this test") },
        )

        val card = job.run()

        assertEquals("one build plus three repairs plus the takeover build", 5, builds)
        assertEquals("exactly three rewrites were allowed", 3, repairs.size)
        for (prompt in repairs) {
            assertTrue(
                "the repair must name the failing file: ${prompt.take(80)}",
                prompt.contains("Your file Screens.kt did not compile."),
            )
            assertTrue(
                "the repair must carry the compiler's line and message",
                prompt.contains("Line ") && prompt.contains("compiler said:"),
            )
            assertTrue("the repair must carry the file's current text", prompt.contains("fun home("))
        }

        val build = requireNotNull(card.steps.firstOrNull { it.id == "build" })
        assertEquals("the build must end finished", StepStatus.DONE, build.status)
        assertTrue("the card must say app code took the file over: '${card.note}'", card.note.contains("Screens.kt"))
        assertTrue("the card must not claim the model fixed it: '${card.note}'", card.note.contains("app code"))
        assertTrue(
            "the file on disk must be app code's version",
            File(project, "Screens.kt").readText().contains("object Screens"),
        )
        assertTrue("the build must be recorded", card.built.isNotBlank())
        assertEquals("the phone test was not run", "not run on a phone by this test", card.tested)
    }
}
