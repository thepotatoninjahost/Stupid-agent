package host.vorv.appbuild

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import host.vorv.agent.ConsentDecision
import host.vorv.forge.PhoneBuilder
import host.vorv.forge.sha256
import host.vorv.tools.ToolContext
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
 * The loop, end to end, with no model key: a fixed writer stands in for the
 * model, everything after it is real.
 *
 * What this proves, and nothing more: the plan is written to disk, the
 * scaffold and the model file land in the project, the **real** [PhoneBuilder]
 * compiles them with the payload's kotlinc, dexes with d8, packs, signs with
 * apksigner and verifies the signature, the delivered APK's bytes and sha256
 * are the ones the card shows, and apksigner/aapt2 agree with the card when
 * asked independently. The phone test step is not run here (there is no phone),
 * so the card's Tested line comes from the injected tester and says so.
 *
 * Toolchain difference from production, stated because it is real: the payload
 * launchers are ARM `.so` files, so this test starts the same jars with the
 * machine's `java` ([JvmToolchain]). The jars, the template and the inventory
 * are the shipped bytes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AppJobEndToEndTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private lateinit var assets: File
    private lateinit var work: File
    private lateinit var builder: PhoneBuilder

    private val planJson = """
        {"name":"Notes","slug":"e2e_notes","screens":[
          {"id":"home","title":"My notes"},
          {"id":"add","title":"New note"},
          {"id":"detail","title":"One note"},
          {"id":"extra_1","title":"About"}],
         "data_fields":["title","body"],"files":["Screens.kt"]}
    """.trimIndent()

    private val screens = """
        package host.vorv.app

        import android.app.Activity
        import android.widget.Button
        import android.widget.EditText
        import android.widget.LinearLayout
        import android.widget.TextView

        object Screens {
            fun home(activity: Activity, body: LinearLayout, notes: List<Note>, onAdd: () -> Unit, onOpen: (String) -> Unit) {
                val add = Button(activity)
                add.text = "Add"
                add.setOnClickListener { onAdd() }
                body.addView(add)
                if (notes.isEmpty()) {
                    val empty = TextView(activity)
                    empty.text = "No notes yet"
                    body.addView(empty)
                }
                for (note in notes) {
                    val row = Button(activity)
                    row.text = note.title
                    row.setOnClickListener { onOpen(note.id) }
                    body.addView(row)
                }
            }

            fun add(activity: Activity, body: LinearLayout, onSave: (String, String) -> Unit) {
                val title = EditText(activity)
                title.hint = "Title"
                body.addView(title)
                val text = EditText(activity)
                text.hint = "Body"
                body.addView(text)
                val save = Button(activity)
                save.text = "Save"
                save.setOnClickListener { onSave(title.text.toString(), text.text.toString()) }
                body.addView(save)
            }

            fun detail(activity: Activity, body: LinearLayout, note: Note, onDelete: () -> Unit) {
                val t = TextView(activity)
                t.text = note.title
                body.addView(t)
                val b = TextView(activity)
                b.text = note.body
                body.addView(b)
                val del = Button(activity)
                del.text = "Delete"
                del.setOnClickListener { onDelete() }
                body.addView(del)
            }
        }
    """.trimIndent()

    @Before
    fun setUp() {
        val reason = JvmBuildEnv.skipReason()
        assumeTrue("real build tools are not on this machine: ${reason ?: ""}", reason == null)
        assets = requireNotNull(JvmBuildEnv.assetsRoot)
        work = Files.createTempDirectory("appjob-e2e").toFile()
        builder = PhoneBuilder(
            JvmBuildEnv.toolchain(),
            { path -> File(assets, path).inputStream() },
            Files.createTempDirectory("e2e-cache").toFile(),
            Files.createTempDirectory("e2e-sign").toFile(),
        )
    }

    @Test
    fun `one sentence becomes a signed apk and the card shows its real numbers`() = runBlocking {
        val prompts = mutableListOf<String>()
        val cards = mutableListOf<AppBuildCard>()
        var built: PhoneBuilder.Build? = null
        val project = File(work, "projects/e2e_notes")
        val identity = AppIdentity.Identity(AppIdentity.PREFIX + ".e2e_notes", AppIdentity.label("Notes"))

        val job = AppJob(
            context = context,
            projectsRoot = File(work, "projects"),
            sentence = "make me a notes app",
            keyFor = { "" },
            ctx = ToolContext(taskId = "e2e", iteration = 0, workspaceUri = null) { ConsentDecision.ALLOWED },
            onCard = { cards += it },
            model = { prompt ->
                prompts += prompt
                when {
                    prompt.contains("Return ONLY this JSON shape") -> planJson
                    prompt.contains("did not compile") -> screens
                    prompt.contains(AppJob.WRITE_MARKER) -> screens
                    else -> null
                }
            },
            builder = { folder, id -> builder.build(folder, "app", id) },
            tester = { _, build ->
                built = build
                AppJob.Tested(false, "not run on a phone by this test")
            },
        )

        val card = job.run()
        val result = requireNotNull(built) { "the builder was never called" }

        // 1. every planned file is on disk, with the planned labels inside.
        assertTrue("Main.kt was not written", File(project, "Main.kt").isFile)
        assertTrue("Store.kt was not written", File(project, "Store.kt").isFile)
        assertTrue("Screens.kt was not written", File(project, "Screens.kt").isFile)
        val main = File(project, "Main.kt").readText()
        assertTrue("Main.kt does not inflate the home layout", main.contains("R.layout.activity_home"))
        val strings = File(project, "res/values/strings.xml").readText()
        for (title in listOf("My notes", "New note", "One note", "About")) {
            assertTrue("strings.xml does not carry the planned title \"$title\"", strings.contains(title))
        }
        val screenSource = File(project, "Screens.kt").readText()
        for (label in listOf("Add", "Save", "Delete", "Title", "Body")) {
            assertTrue("Screens.kt does not carry the label \"$label\"", screenSource.contains("\"$label\""))
        }
        assertEquals("the written files were not all planned files", "1 of 1 files written", card.wrote)

        // 2. the build produced a real APK with real bytes and sha256.
        assertTrue("build failed: ${result.steps.joinToString()} / ${result.error}", result.ok)
        val apk = requireNotNull(result.apk) { "the build reported success with no APK" }
        assertTrue("the APK is empty", apk.length() > 0)
        assertEquals("the APK path is not inside the project", project.canonicalFile, apk.canonicalFile.parentFile)
        assertEquals("sha256 on the build is not the file's", sha256(apk), result.sha256)
        assertEquals("bytes on the build are not the file's", apk.length(), result.bytes)
        assertEquals("the package is not the planned one", identity.packageName, result.packageName)
        assertEquals("the label is not the planned one", identity.label, result.label)

        // 3. apksigner verified the signature inside the build, and does so here.
        assertTrue(
            "the build did not report a verify step: ${result.steps.joinToString()}",
            result.steps.any { it.startsWith("verify:") && it.contains("certificate DN") },
        )
        val apksigner = File(requireNotNull(JvmBuildEnv.assetsRoot), "forge/tools/apksigner.jar")
        val verify = run(listOf(File(JvmBuildEnv.javaHome, "bin/java").absolutePath, "-jar", apksigner.absolutePath, "verify", "--print-certs", apk.absolutePath))
        assertEquals("independent apksigner verify failed: $verify", 0, verify.exit)
        assertTrue("apksigner did not name a signer: $verify", verify.output.contains("certificate DN: CN=Vorv"))

        // 4. aapt2 shows the planned package and label inside the finished APK.
        val aapt2 = aapt2()
        assumeTrue("aapt2 is not on this machine; the badging check is skipped", aapt2 != null)
        val badging = run(listOf(aapt2!!.absolutePath, "dump", "badging", apk.absolutePath))
        assertEquals("aapt2 failed: ${badging.output}", 0, badging.exit)
        assertTrue(
            "badging does not show the planned package: ${badging.output.lineSequence().take(3).joinToString()}",
            badging.output.contains("package: name='${identity.packageName}'"),
        )
        assertTrue(
            "badging does not show the planned label",
            badging.output.contains("application: label='${identity.label}'"),
        )

        // 5. the card carries the same real numbers, not the stub's words.
        assertEquals("the card must have five lines", 5, card.lines().size)
        assertTrue(card.plan.contains("Notes"))
        assertTrue(card.built.contains(result.bytes.toString()))
        assertTrue(card.built.contains(requireNotNull(result.sha256).take(16)))
        assertEquals("the tester's line must be the card's tested line", "not run on a phone by this test", card.tested)
        assertFalse("the stub text leaked into the built line", card.built.contains("stub"))
    }

    /**
     * Slice 2's evidence: a launcher and four more screens, a real layout per
     * screen, real resources, an adaptive icon, a model manifest edit, a model
     * values file, values passed between activities and the model's own layout
     * override taken into the APK. The APK is checked with the real aapt2.
     */
    @Test
    fun `the fixed writer builds a five screen app with real resources and an icon`() = runBlocking {
        val cards = mutableListOf<AppBuildCard>()
        var built: PhoneBuilder.Build? = null
        val project = File(work, "projects/notes")
        val identity = AppIdentity.Identity(AppIdentity.PREFIX + ".notes", AppIdentity.label("Notes"))
        val reply = multiFileReply()

        val job = AppJob(
            context = context,
            projectsRoot = File(work, "projects"),
            sentence = "make me a notes app with an about screen",
            keyFor = { "" },
            ctx = ToolContext(taskId = "e2e-big", iteration = 0, workspaceUri = null) { ConsentDecision.ALLOWED },
            onCard = { cards += it },
            model = { prompt ->
                when {
                    prompt.contains("Return ONLY this JSON shape") -> fiveScreenJson()
                    prompt.contains(AppJob.WRITE_MARKER) -> reply
                    else -> null
                }
            },
            builder = { folder, id -> builder.build(folder, "app", id) },
            tester = { _, build ->
                built = build
                AppJob.Tested(false, "not run on a phone by this test")
            },
        )

        val card = job.run()
        val result = requireNotNull(built) { "the builder was never called: ${card.note}" }
        assertTrue("build failed: ${result.steps.joinToString(" | ").take(1200)} / ${result.error}", result.ok)
        val apk = requireNotNull(result.apk)

        // 1. every planned model file landed, in the plan's order.
        assertEquals("5 of 5 files written", card.wrote)
        assertTrue(File(project, "Screens.kt").isFile)
        assertTrue(File(project, "res/values/model.xml").isFile)
        assertTrue(File(project, "ExtraInfo.kt").isFile)
        assertTrue("the model layout override did not land", File(project, "res/layout/activity_home.xml").readText().contains("ScrollView"))
        assertTrue(
            "the model manifest edit did not merge",
            File(project, "AndroidManifest.xml").readText().contains("host.vorv.app.ExtraInfo"),
        )

        // 2. the scaffold filled the layouts the model left out, and said so.
        assertTrue("no fallback layout for activity_add.xml", File(project, "res/layout/activity_add.xml").isFile)
        assertTrue("the card must say a layout was generated: '${card.note}'", card.note.contains("activity_add.xml"))
        assertTrue("the card must say it was generated: '${card.note}'", card.note.contains("generated"))

        // 3. the APK carries real compiled resources and an icon.
        val entries = ZipFile(apk).use { zip -> zip.entries().toList().map { it.name } }
        for (name in listOf(
            "AndroidManifest.xml", "resources.arsc", "classes.dex",
            "res/layout/activity_home.xml", "res/layout/activity_add.xml",
            "res/mipmap-anydpi-v26/ic_launcher.xml", "res/mipmap-xxxhdpi/ic_launcher.png",
            "res/drawable/ic_launcher_foreground.xml",
        )) {
            assertTrue("the APK has no $name: $entries", entries.contains(name))
        }
        println("SLICE2 APK: ${apk.name} ${apk.length()} bytes, sha256 ${result.sha256}, ${entries.size} entries")
        println("SLICE2 PROJECT FILES: " + project.walkTopDown().filter { it.isFile }.count())
        assertEquals("bytes on the build are not the file's", apk.length(), result.bytes)
        assertEquals("sha256 on the build is not the file's", sha256(apk), result.sha256)

        // 4. the real aapt2 reads the package, the label, the launcher, the icon.
        val aapt2 = aapt2()
        assumeTrue("aapt2 is not on this machine; the resource checks are skipped", aapt2 != null)
        val badging = run(listOf(aapt2!!.absolutePath, "dump", "badging", apk.absolutePath))
        assertEquals("aapt2 badging failed: ${badging.output}", 0, badging.exit)
        assertTrue(badging.output.contains("package: name='${identity.packageName}'"))
        assertTrue(badging.output.contains("application: label='${identity.label}'"))
        assertTrue("no launcher activity: ${badging.output.take(600)}", badging.output.contains("launchable-activity: name='host.vorv.app.Main'"))
        assertTrue("no icon in the badging: ${badging.output.take(600)}", badging.output.contains("application-icon-"))

        val resources = run(listOf(aapt2.absolutePath, "dump", "resources", apk.absolutePath))
        assertEquals("aapt2 resources failed: ${resources.output}", 0, resources.exit)
        for (resource in listOf(
            "string/model_note", "string/app_name", "layout/activity_home",
            "layout/activity_extra_2", "mipmap/ic_launcher", "style/AppTheme", "color/primary",
        )) {
            assertTrue("aapt2 does not see $resource in the table", resources.output.contains(resource))
        }

        val manifest = run(listOf(aapt2.absolutePath, "dump", "xmltree", "--file", "AndroidManifest.xml", apk.absolutePath))
        assertEquals("aapt2 xmltree failed: ${manifest.output}", 0, manifest.exit)
        assertEquals(
            "the manifest must declare six activities (five screens and the model's edit)",
            6,
            Regex("E: activity").findAll(manifest.output).count(),
        )
        assertTrue("the model's activity is not in the compiled manifest", manifest.output.contains("ExtraInfo"))

        val home = run(listOf(aapt2.absolutePath, "dump", "xmltree", "--file", "res/layout/activity_home.xml", apk.absolutePath))
        assertEquals("aapt2 xmltree on the layout failed: ${home.output}", 0, home.exit)
        assertTrue("the model's home layout was not the one compiled into the APK", home.output.contains("E: ScrollView"))

        // 5. values passed between activities are real code in the APK's sources.
        val main = File(project, "Main.kt").readText()
        assertTrue("the launcher does not open the extra activity", main.contains("Extra1Activity::class.java"))
        assertTrue("the launcher passes no value", main.contains("putExtra("))
        assertTrue("the extra activity reads no value", File(project, "Extra1Activity.kt").readText().contains("getStringExtra("))
    }

    /** Five model files in one reply: Kotlin, a layout, values, a manifest edit, a class. */
    private fun multiFileReply(): String = """
        === FILE: Screens.kt ===
        package host.vorv.app

        import android.app.Activity
        import android.widget.Button
        import android.widget.LinearLayout

        object Screens {
            fun home(activity: Activity, list: LinearLayout, notes: List<Note>, onAdd: () -> Unit, onOpen: (String) -> Unit) {
                if (notes.isEmpty()) {
                    val empty = Button(activity)
                    empty.text = "No notes yet"
                    list.addView(empty)
                }
                for (note in notes) {
                    val row = Button(activity)
                    row.text = note.title
                    row.setOnClickListener { onOpen(note.id) }
                    list.addView(row)
                }
                val add = Button(activity)
                add.text = "Add"
                add.setOnClickListener { onAdd() }
                list.addView(add)
            }
        }
        === FILE: res/layout/activity_home.xml ===
        <?xml version="1.0" encoding="utf-8"?>
        <ScrollView xmlns:android="http://schemas.android.com/apk/res/android"
            android:layout_width="match_parent"
            android:layout_height="match_parent">
            <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
                android:orientation="vertical"
                android:layout_width="match_parent"
                android:layout_height="wrap_content"
                android:padding="20dp">
                <TextView android:id="@+id/title"
                    android:layout_width="wrap_content"
                    android:layout_height="wrap_content"
                    android:text="@string/home_title"
                    android:textSize="26sp"/>
                <TextView
                    android:layout_width="wrap_content"
                    android:layout_height="wrap_content"
                    android:text="@string/model_note"/>
                <LinearLayout android:id="@+id/list"
                    android:layout_width="match_parent"
                    android:layout_height="wrap_content"
                    android:orientation="vertical"/>
                <LinearLayout android:id="@+id/nav"
                    android:layout_width="match_parent"
                    android:layout_height="wrap_content"
                    android:orientation="vertical"/>
                <Button android:id="@+id/add"
                    android:layout_width="wrap_content"
                    android:layout_height="wrap_content"
                    android:text="@string/add"/>
            </LinearLayout>
        </ScrollView>
        === FILE: res/values/model.xml ===
        <?xml version="1.0" encoding="utf-8"?>
        <resources><string name="model_note">Custom note from the model</string></resources>
        === FILE: Manifest.extra.xml ===
        <manifest xmlns:android="http://schemas.android.com/apk/res/android">
            <application>
                <activity android:name=".ExtraInfo" android:exported="false"/>
            </application>
        </manifest>
        === FILE: ExtraInfo.kt ===
        package host.vorv.app

        import android.app.Activity
        import android.os.Bundle
        import android.widget.TextView

        class ExtraInfo : Activity() {
            override fun onCreate(savedInstanceState: Bundle?) {
                super.onCreate(savedInstanceState)
                setContentView(TextView(this))
            }
        }
    """.trimIndent()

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
