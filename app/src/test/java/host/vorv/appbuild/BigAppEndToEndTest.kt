package host.vorv.appbuild

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import host.vorv.agent.ConsentDecision
import host.vorv.forge.PhoneBuilder
import host.vorv.forge.sha256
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
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

/**
 * A big app, not a sample: eight screens, a list and a detail screen, a
 * settings screen, saved data that survives a process exit, and an icon.
 *
 * The model is a stand-in that answers one step at a time. Everything after it
 * is real: the payload's Kotlin compiler, d8, the resource compiler, the
 * packer, apksigner, aapt2, and the generated app's own Store.kt run in two
 * separate JVMs.
 *
 * Not proved here: the phone. Nothing in this file installs or taps anything,
 * so the card's Tested line is the stand-in's words and says so.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BigAppEndToEndTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private lateinit var assets: File
    private lateinit var work: File
    private lateinit var builder: PhoneBuilder

    @Before
    fun setUp() {
        val reason = JvmBuildEnv.skipReason()
        assumeTrue("real build tools are not on this machine: ${reason ?: ""}", reason == null)
        assets = requireNotNull(JvmBuildEnv.assetsRoot)
        work = Files.createTempDirectory("big-app").toFile()
        builder = PhoneBuilder(
            JvmBuildEnv.toolchain(),
            { path -> File(assets, path).inputStream() },
            Files.createTempDirectory("big-cache").toFile(),
            Files.createTempDirectory("big-sign").toFile(),
        )
    }

    @Test
    fun `eight screens, a detail screen, settings, an icon and saved data`() = runBlocking {
        val plan = eightScreenPlan()
        val projects = File(work, "projects")
        val project = File(projects, plan.slug)
        val cards = mutableListOf<AppBuildCard>()
        var built: PhoneBuilder.Build? = null

        val job = AppJob(
            context = context,
            projectsRoot = projects,
            sentence = "make me a notes app with settings and an archive",
            keyFor = { "" },
            ctx = ToolContext(taskId = "big-app", iteration = 0, workspaceUri = null) { ConsentDecision.ALLOWED },
            onCard = { cards += it },
            model = { prompt ->
                if (prompt.contains("Return ONLY this JSON shape")) eightScreenJson()
                else StepModel.reply(prompt, plan)
            },
            builder = { folder, id ->
                builder.build(folder, "app", id).also { built = it }
            },
            tester = { _, _ -> AppJob.Tested(false, "not run on a phone by this test") },
        )

        val card = job.run()
        val result = requireNotNull(built) { "the builder was never called: ${card.note}" }
        assertTrue("build failed: ${result.steps.joinToString(" | ").take(1500)} / ${result.error}", result.ok)
        val apk = requireNotNull(result.apk)
        val identity = AppIdentity.Identity(AppIdentity.PREFIX + "." + plan.slug, AppIdentity.label(plan.name))

        // 1. eight screens, each with its own layout and activity.
        val layouts = plan.screens.map { plan.layoutFor(it) }
        for (layout in layouts) assertTrue("no layout on disk: $layout", File(project, layout).isFile)
        assertTrue("no activity for extra_5", File(project, "Extra5Activity.kt").isFile)
        assertTrue("no settings string", File(project, "res/values/strings.xml").readText().contains("Settings"))
        assertTrue("the launcher must open every extra screen", File(project, "Main.kt").readText().contains("Extra5Activity::class.java"))
        assertTrue("no icon in the project", File(project, "res/mipmap-xxxhdpi/ic_launcher.png").isFile)
        assertTrue("the job must record every step", card.steps.size == 17)
        assertTrue("every step but the phone test must be finished", card.steps.dropLast(1).all { it.complete })

        // 2. the APK is real, signed, and carries the screens and the icon.
        assertEquals("the package is not the planned one", identity.packageName, result.packageName)
        assertEquals("bytes on the build are not the file's", apk.length(), result.bytes)
        assertEquals("sha256 on the build is not the file's", sha256(apk), result.sha256)
        val entries = ZipFile(apk).use { zip -> zip.entries().toList().map { it.name } }
        // A standalone app must carry the Kotlin runtime inside its own dex.
        // Without it the APK installs and crashes on first open with
        // ClassNotFoundException: kotlin.jvm.internal.Intrinsics.
        val dexBytes = ZipFile(apk).use { zip ->
            requireNotNull(zip.getEntry("classes.dex")) { "APK has no classes.dex" }
            zip.getInputStream(zip.getEntry("classes.dex")).use { it.readBytes() }
        }
        assertTrue(
            "the APK's dex must carry the Kotlin runtime (kotlin.jvm.internal.Intrinsics)",
            String(dexBytes, Charsets.ISO_8859_1).contains("Lkotlin/jvm/internal/Intrinsics;"),
        )
        for (name in listOf(
            "AndroidManifest.xml", "resources.arsc", "classes.dex",
            "res/layout/activity_home.xml", "res/layout/activity_detail.xml",
            "res/layout/activity_extra_2.xml", "res/layout/activity_extra_5.xml",
            "res/mipmap-anydpi-v26/ic_launcher.xml", "res/mipmap-xxxhdpi/ic_launcher.png",
        )) {
            assertTrue("the APK has no $name: $entries", entries.contains(name))
        }

        // 3. aapt2 reads the package, the eight activities and the settings string.
        val aapt2 = aapt2()
        assumeTrue("aapt2 is not on this machine; the resource checks are skipped", aapt2 != null)
        val badging = run(listOf(aapt2!!.absolutePath, "dump", "badging", apk.absolutePath))
        assertEquals("aapt2 badging failed: ${badging.output}", 0, badging.exit)
        assertTrue(badging.output.contains("package: name='${identity.packageName}'"))
        assertTrue(badging.output.contains("application: label='${identity.label}'"))
        assertTrue("no launcher activity", badging.output.contains("launchable-activity: name='host.vorv.app.Main'"))
        assertTrue("no icon in the badging", badging.output.contains("application-icon-"))

        val resources = run(listOf(aapt2.absolutePath, "dump", "resources", apk.absolutePath))
        assertEquals("aapt2 resources failed: ${resources.output}", 0, resources.exit)
        for (resource in plan.screens.map { "layout/activity_${it.id}" } +
            listOf("string/extra_2_title", "string/model_note", "mipmap/ic_launcher", "style/AppTheme")) {
            assertTrue("aapt2 does not see $resource", resources.output.contains(resource))
        }

        val manifest = run(listOf(aapt2.absolutePath, "dump", "xmltree", "--file", "AndroidManifest.xml", apk.absolutePath))
        assertEquals("aapt2 xmltree failed: ${manifest.output}", 0, manifest.exit)
        assertEquals(
            "the manifest must declare eight screens and the model's extra activity",
            9,
            Regex("E: activity").findAll(manifest.output).count(),
        )

        // 4. the app's own saved data survives a real process exit.
        val store = File(project, "Store.kt")
        assertTrue("the job wrote no Store.kt", store.isFile)
        val classes = StoreRestart.compile(File(work, "restart"), store)
        val data = File(work, "restart/data").apply { mkdirs() }
        val write = StoreRestart.write(classes, data)
        assertEquals("the write process failed: ${write.output}", 0, write.exit)
        assertTrue("the write process saved nothing: ${write.output}", write.output.contains("count=1"))
        val read = StoreRestart.read(classes, data)
        assertEquals("the read process failed: ${read.output}", 0, read.exit)
        assertTrue("the note did not survive the process exit: ${read.output}", read.output.contains("title=Survives"))
        assertTrue("the opened screen did not survive: ${read.output}", read.output.contains("last=detail"))

        // 5. the numbers he asked for.
        val projectFiles = project.walkTopDown().filter { it.isFile }.count()
        println("SLICE3 APK: ${apk.name}, ${apk.length()} bytes, package ${result.packageName}, sha256 ${result.sha256}")
        println("SLICE3 ENTRIES: ${entries.size}; PROJECT FILES: $projectFiles; SCREENS: ${plan.screens.size}")
        assertTrue("the APK is smaller than an eight-screen app should be", apk.length() > 20_000)
        assertTrue("fewer project files than the build needs", projectFiles >= 25)
        assertEquals("the card's bytes are not the file's", true, card.built.contains(apk.length().toString()))
        assertEquals("not run on a phone by this test", card.tested)
    }

    private data class Run(val exit: Int, val output: String)

    private fun run(argv: List<String>): Run {
        val process = ProcessBuilder(argv).redirectErrorStream(true).start()
        val text = process.inputStream.bufferedReader().readText().take(8_000)
        process.waitFor(120, TimeUnit.SECONDS)
        return Run(if (process.isAlive) -1 else process.exitValue(), text)
    }

    private fun aapt2(): File? {
        System.getenv("AAPT2")?.let { if (File(it).canExecute()) return File(it) }
        File("/tmp/tools/aapt2").takeIf { it.canExecute() }?.let { return it }
        val sdk = System.getenv("ANDROID_HOME") ?: System.getenv("ANDROID_SDK_ROOT") ?: return null
        return File(sdk, "build-tools").listFiles()
            ?.sortedByDescending { it.name }
            ?.map { File(it, "aapt2") }
            ?.firstOrNull { it.canExecute() }
    }
}
