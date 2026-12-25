package host.vorv.appbuild

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/**
 * Proved persistence across a real process death.
 *
 * The generated app's own `Store.kt` is compiled here with the payload's
 * Kotlin compiler, then run in **two separate `java` processes**: the first
 * writes a note and marks the opened screen, the process exits, and a second,
 * fresh process reads the same directory back. Nothing is shared in memory;
 * the bytes on disk are the only thing that carries the state.
 *
 * Not proved here: a real Android process kill by the launcher. That needs the
 * phone and the owner's tap.
 */
class RestartPersistenceTest {

    private lateinit var tools: File
    private lateinit var work: File

    @Before
    fun setUp() {
        val reason = JvmBuildEnv.skipReason()
        assumeTrue("real build tools are not on this machine: ${reason ?: ""}", reason == null)
        tools = File(requireNotNull(JvmBuildEnv.assetsRoot), "forge/tools")
        work = Files.createTempDirectory("restart-persistence").toFile()
    }

    @Test
    fun `state written before a process exit is read back by a new process`() {
        val plan = fiveScreenPlan()
        val scaffold: Map<String, String> =
            AppScaffold.files(plan, AppIdentity.Identity("host.vorv.app.notes", "Notes")).associate { it.name to it.text }
        val store = scaffold["Store.kt"] ?: error("the scaffold writes no Store.kt")

        val sources = File(work, "src").apply { mkdirs() }
        File(sources, "Store.kt").writeText(store)
        File(sources, "Harness.kt").writeText(harness)

        val classes = File(work, "classes").apply { mkdirs() }
        val compiled = kotlinc(sources, classes)
        assertEquals("the generated store must compile on a plain JVM:\n$compiled", 0, compiled.exit)

        val data = File(work, "data").apply { mkdirs() }
        val write = java(classes, data, "write")
        assertEquals("the write process failed: ${write.output}", 0, write.exit)
        assertTrue("the first process must report one note: ${write.output}", write.output.contains("count=1"))

        // Process one is gone. A new JVM, no shared state, reads the same folder.
        val read = java(classes, data, "read")
        assertEquals("the read process failed: ${read.output}", 0, read.exit)
        assertTrue("the note did not survive the process death: ${read.output}", read.output.contains("count=1"))
        assertTrue("the title did not survive: ${read.output}", read.output.contains("title=Survives"))
        assertTrue("the opened screen did not survive: ${read.output}", read.output.contains("last=detail"))
        assertTrue("the value passed with it did not survive: ${read.output}", read.output.contains("before the kill"))
    }

    private val harness = """
        package host.vorv.app

        import java.io.File

        fun main(args: Array<String>) {
            val store = Store(File(args[0], "notes.txt"))
            if (args[1] == "write") {
                store.add("Survives", "a process death")
                store.markOpened("detail", "a note from before the kill")
                println("count=" + store.all().size)
            } else {
                val notes = store.all()
                println("count=" + notes.size)
                println("title=" + (notes.firstOrNull()?.title ?: "none"))
                println("last=" + (store.lastOpened() ?: "none"))
            }
        }
    """.trimIndent()

    private fun kotlinc(sources: File, out: File): Run {
        val compiler = tools.listFiles()?.firstOrNull { it.name.startsWith("kotlin-compiler-embeddable") }
            ?: return Run(-1, "no kotlin compiler jar in ${tools.path}")
        val stdlib = tools.listFiles()?.firstOrNull { it.name.startsWith("kotlin-stdlib") }
            ?: return Run(-1, "no kotlin stdlib jar in ${tools.path}")
        val coroutines = tools.listFiles()?.firstOrNull { it.name.startsWith("kotlinx-coroutines-core") }
        val annotations = tools.listFiles()?.firstOrNull { it.name.startsWith("annotations-") }
        val runtime = listOfNotNull(compiler, stdlib, coroutines, annotations)
            .joinToString(File.pathSeparator) { it.absolutePath }
        val argv = listOf(
            File(JvmBuildEnv.javaHome, "bin/java").absolutePath,
            "-cp", runtime,
            "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
            "-no-stdlib", "-no-reflect",
            "-classpath", stdlib.absolutePath,
            "-d", out.absolutePath,
            *sources.listFiles().orEmpty().map { it.absolutePath }.toTypedArray(),
        )
        return execute(argv)
    }

    private fun java(classes: File, data: File, mode: String): Run {
        val stdlib = tools.listFiles()?.firstOrNull { it.name.startsWith("kotlin-stdlib") }
        val argv = listOf(
            File(JvmBuildEnv.javaHome, "bin/java").absolutePath,
            "-cp", classes.absolutePath + File.pathSeparator + (stdlib?.absolutePath ?: ""),
            "host.vorv.app.HarnessKt", data.absolutePath, mode,
        )
        return execute(argv)
    }

    private data class Run(val exit: Int, val output: String)

    private fun execute(argv: List<String>): Run {
        val process = ProcessBuilder(argv).redirectErrorStream(true).start()
        val text = process.inputStream.bufferedReader().readText().take(8_000)
        if (!process.waitFor(180, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            return Run(-1, text + "\n(timed out)")
        }
        return Run(process.exitValue(), text)
    }
}
