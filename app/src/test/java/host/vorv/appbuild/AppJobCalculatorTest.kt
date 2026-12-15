package host.vorv.appbuild

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import host.vorv.agent.ConsentDecision
import host.vorv.forge.PhoneBuilder
import host.vorv.tools.ToolContext
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
 * The owner asked for a calculator, not a notes app.
 *
 * Two proofs:
 *  1. the job takes its plan from the request: screens "Calculator" and "History",
 *     fields "expression" and "result", and every scaffold file is generated from
 *     that plan — no notes strings, no home/add/detail shape;
 *  2. the same project compiles with the real phone payload (kotlinc, d8,
 *     resources, apksigner) into a signed APK that carries the calculator
 *     layouts and strings.
 *
 * What is not proved here: the phone itself. No APK is installed or tapped.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AppJobCalculatorTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()

    private val planJson = """
        {"name":"Calculator","slug":"calculator","screens":[
          {"id":"calc","title":"Calculator"},
          {"id":"history","title":"History"}],
         "data_fields":["expression","result"],"files":["Screens.kt"]}
    """.trimIndent()

    private val screensReply = """
        === FILE: Screens.kt ===
        package host.vorv.app

        import android.app.Activity
        import android.widget.Button
        import android.widget.LinearLayout
        import android.widget.TextView

        object Screens {
            fun show(activity: Activity, screen: String, list: LinearLayout, entries: List<Entry>, onOpen: (String) -> Unit) {
                if (entries.isEmpty()) {
                    val empty = TextView(activity)
                    empty.text = "Nothing saved yet"
                    list.addView(empty)
                }
                for (e in entries) {
                    val row = Button(activity)
                    row.text = e.expression + " = " + e.result
                    row.setOnClickListener { onOpen(e.id) }
                    list.addView(row)
                }
            }
        }
    """.trimIndent()

    /** A layout that declares every id the prompt asks the model to bind. */
    private fun layoutFromPrompt(prompt: String): String? {
        val marker = "@+id/ :"
        val line = prompt.lineSequence().firstOrNull { it.contains(marker) } ?: return null
        val ids = line.substringAfter(marker).split(',').map { it.trim() }.filter { it.isNotEmpty() }
        val path = Regex("=== FILE: (res/layout/activity_[a-z0-9_]+\\.xml) ===")
            .find(prompt)?.groupValues?.get(1) ?: return null
        val body = buildString {
            appendLine("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
            appendLine("<LinearLayout xmlns:android=\"http://schemas.android.com/apk/res/android\"")
            appendLine("    android:orientation=\"vertical\"")
            appendLine("    android:layout_width=\"match_parent\"")
            appendLine("    android:layout_height=\"match_parent\">")
            for (id in ids) {
                val tag = when {
                    id == "list" || id == "nav" -> "LinearLayout"
                    id.startsWith("input_") -> "EditText"
                    id == "save" || id == "back" || id == "add" || id == "delete" -> "Button"
                    else -> "TextView"
                }
                appendLine("    <$tag android:id=\"@+id/$id\"")
                appendLine("        android:layout_width=\"match_parent\"")
                appendLine("        android:layout_height=\"wrap_content\"/>")
            }
            appendLine("</LinearLayout>")
        }
        return "=== FILE: $path ===\n$body"
    }

    private fun modelReply(prompt: String): String? = when {
        prompt.contains("Return ONLY this JSON shape") -> planJson
        prompt.contains("Step: screen:") -> layoutFromPrompt(prompt)
        prompt.contains("Step: content:") -> screensReply
        else -> null
    }

    @Test
    fun `a calculator request produces a calculator project, not a notes app`() = runBlocking {
        val projects = Files.createTempDirectory("calculator-job").toFile()
        val prompts = mutableListOf<String>()
        val cards = mutableListOf<AppBuildCard>()
        var built = false

        val job = AppJob(
            context = context,
            projectsRoot = projects,
            sentence = "make me a calculator app for sums",
            keyFor = { "" },
            ctx = ToolContext(taskId = "calc", iteration = 0, workspaceUri = null) { ConsentDecision.ALLOWED },
            onCard = { cards += it },
            model = { prompt ->
                prompts += prompt
                modelReply(prompt)
            },
            builder = { folder, id ->
                built = true
                PhoneBuilder.Build(true, File(folder, "app.apk"), listOf("build: stub"), null, id.packageName, id.label)
            },
            tester = { _, _ -> AppJob.Tested(true, "stub phone test passed") },
        )

        val card = job.run()

        val planPrompt = prompts.firstOrNull { it.contains("Return ONLY this JSON shape") }.orEmpty()
        assertTrue("the plan prompt was never asked", planPrompt.isNotBlank())
        assertFalse(
            "the plan prompt still forces a notes app: ${planPrompt.take(500)}",
            planPrompt.contains("always a notes app", ignoreCase = true),
        )
        assertTrue("the plan must come from the request", planPrompt.contains("calculator"))

        val project = File(projects, "calculator")
        assertTrue("the project folder is not the requested app's: ${projects.list()?.toList()}", project.isDirectory)
        assertTrue("the job did not build: ${card.note}", built)

        val main = File(project, "Main.kt").readText()
        assertTrue("Main.kt must inflate the calculator layout: $main", main.contains("R.layout.activity_calc"))
        assertTrue("Main.kt must open the History screen", main.contains("HistoryActivity::class.java"))

        val historyLayout = File(project, "res/layout/activity_history.xml")
        assertTrue("there is no layout for the requested History screen", historyLayout.isFile)
        val historyXml = historyLayout.readText()
        assertTrue("History layout must bind the expression field", historyXml.contains("@+id/input_expression"))
        assertTrue("History layout must bind the result field", historyXml.contains("@+id/input_result"))

        val store = File(project, "Store.kt").readText()
        assertTrue("Store must hold the expression field: $store", store.contains("val expression: String"))
        assertTrue("Store must hold the result field: $store", store.contains("val result: String"))
        assertTrue("Store.add must take the planned fields", store.contains("fun add(expression: String, result: String)"))
        assertFalse("Store still holds the notes fields", store.contains("val title: String, val body: String"))

        val strings = File(project, "res/values/strings.xml").readText()
        assertTrue("strings.xml must carry the Calculator title: $strings", strings.contains(">Calculator<"))
        assertTrue("strings.xml must carry the History title: $strings", strings.contains(">History<"))

        val notesWords = listOf("No notes yet", "New note", "One note")
        for (file in project.walkTopDown().filter { it.isFile && it.extension in setOf("kt", "xml") }) {
            val text = file.readText()
            for (word in notesWords) {
                assertFalse("${file.name} still carries the notes text \"$word\"", text.contains(word))
            }
        }

        assertTrue("card plan: ${card.plan}", card.plan.contains("Calculator"))
        assertTrue("card plan: ${card.plan}", card.plan.contains("History"))
    }

    @Test
    fun `the calculator app compiles to a signed APK with its own layouts and titles`() = runBlocking {
        val reason = JvmBuildEnv.skipReason()
        assumeTrue("real build tools are not on this machine: ${reason ?: ""}", reason == null)
        val assets = requireNotNull(JvmBuildEnv.assetsRoot)
        val work = Files.createTempDirectory("calculator-apk").toFile()
        val builder = PhoneBuilder(
            JvmBuildEnv.toolchain(),
            { path -> File(assets, path).inputStream() },
            Files.createTempDirectory("calc-cache").toFile(),
            Files.createTempDirectory("calc-sign").toFile(),
        )
        val projects = File(work, "projects")
        var built: PhoneBuilder.Build? = null

        val job = AppJob(
            context = context,
            projectsRoot = projects,
            sentence = "make me a calculator app for sums",
            keyFor = { "" },
            ctx = ToolContext(taskId = "calc-apk", iteration = 0, workspaceUri = null) { ConsentDecision.ALLOWED },
            onCard = { },
            model = { prompt -> modelReply(prompt) },
            builder = { folder, id -> builder.build(folder, "app", id).also { built = it } },
            tester = { _, _ -> AppJob.Tested(false, "not run on a phone by this test") },
        )

        val card = job.run()
        val result = requireNotNull(built) { "the builder was never called: ${card.note}" }
        assertTrue("build failed: ${result.steps.joinToString(" | ").take(1200)} / ${result.error}", result.ok)
        val apk = requireNotNull(result.apk)

        val entries = ZipFile(apk).use { zip -> zip.entries().toList().map { it.name } }
        for (name in listOf(
            "AndroidManifest.xml", "resources.arsc", "classes.dex",
            "res/layout/activity_calc.xml", "res/layout/activity_history.xml",
        )) {
            assertTrue("the APK has no $name: $entries", entries.contains(name))
        }
        assertEquals("not run on a phone by this test", card.tested)

        val aapt2 = aapt2()
        assumeTrue("aapt2 is not on this machine; the resource checks are skipped", aapt2 != null)
        val badging = run(listOf(aapt2!!.absolutePath, "dump", "badging", apk.absolutePath))
        assertEquals("aapt2 badging failed: ${badging.output}", 0, badging.exit)
        assertTrue(badging.output.contains("package: name='host.vorv.app.calculator'"))
        assertTrue(badging.output.contains("application: label='Calculator'"))
        val resources = run(listOf(aapt2.absolutePath, "dump", "resources", apk.absolutePath))
        assertEquals("aapt2 resources failed: ${resources.output}", 0, resources.exit)
        for (resource in listOf(
            "layout/activity_calc", "layout/activity_history", "string/calc_title", "string/history_title",
        )) {
            assertTrue("aapt2 does not see $resource", resources.output.contains(resource))
        }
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
