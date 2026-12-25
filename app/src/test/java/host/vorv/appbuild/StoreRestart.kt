package host.vorv.appbuild

import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Runs a generated app's own `Store.kt` in two separate JVMs.
 *
 * The file the job wrote is compiled with the payload's Kotlin compiler, then
 * one process writes a note and exits, and a second, fresh process reads the
 * same folder. Nothing is shared in memory: the bytes on disk carry the state.
 * A JVM on this machine stands in for Android's runtime; the source under test
 * is the exact file the job wrote, not a copy written for the test.
 */
internal object StoreRestart {

    data class Run(val exit: Int, val output: String)

    /** Compiles the project's own Store.kt with the write/read harness. */
    fun compile(work: File, store: File): File {
        val sources = File(work, "src").apply { mkdirs() }
        store.copyTo(File(sources, "Store.kt"), overwrite = true)
        File(sources, "Harness.kt").writeText(harness)
        val classes = File(work, "classes").apply { mkdirs() }
        val result = kotlinc(sources, classes)
        check(result.exit == 0) { "the generated Store.kt did not compile:\n${result.output.take(4_000)}" }
        return classes
    }

    fun write(classes: File, data: File): Run = java(classes, data, "write")

    fun read(classes: File, data: File): Run = java(classes, data, "read")

    val harness = """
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

    private fun tools(): File = File(requireNotNull(JvmBuildEnv.assetsRoot), "forge/tools")

    private fun kotlinc(sources: File, out: File): Run {
        val dir = tools()
        val compiler = dir.listFiles()?.firstOrNull { it.name.startsWith("kotlin-compiler-embeddable") }
            ?: return Run(-1, "no kotlin compiler jar in ${dir.path}")
        val stdlib = dir.listFiles()?.firstOrNull { it.name.startsWith("kotlin-stdlib") }
            ?: return Run(-1, "no kotlin stdlib jar in ${dir.path}")
        val coroutines = dir.listFiles()?.firstOrNull { it.name.startsWith("kotlinx-coroutines-core") }
        val annotations = dir.listFiles()?.firstOrNull { it.name.startsWith("annotations-") }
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
        val stdlib = tools().listFiles()?.firstOrNull { it.name.startsWith("kotlin-stdlib") }
        val argv = listOf(
            File(JvmBuildEnv.javaHome, "bin/java").absolutePath,
            "-cp", classes.absolutePath + File.pathSeparator + (stdlib?.absolutePath ?: ""),
            "host.vorv.app.HarnessKt", data.absolutePath, mode,
        )
        return execute(argv)
    }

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
