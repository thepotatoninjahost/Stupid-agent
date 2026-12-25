package host.vorv.appbuild

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/**
 * A job that survives a real process death.
 *
 * The harness is compiled with the payload's Kotlin compiler against the
 * shipped [JobState], [JobStore] and [JobCursor] classes, then run in two
 * separate `java` processes. The first one halts with `Runtime.halt(9)` after
 * its third step — no shutdown hook, no flush, the same sudden death Android
 * gives an app. The second process starts from the same folder and must run
 * only the steps that were not finished. Nothing is shared in memory.
 *
 * Not proved here: the Android launcher killing the app. The mechanism is the
 * same one, but only the owner's phone can prove the phone.
 */
class JobProcessKillTest {

    private lateinit var work: File

    @Before
    fun setUp() {
        val reason = JvmBuildEnv.skipReason()
        assumeTrue("real build tools are not on this machine: ${reason ?: ""}", reason == null)
        work = Files.createTempDirectory("job-kill").toFile()
    }

    @Test
    fun `a job killed after three steps resumes at the fourth and does not start over`() {
        val classes = compileHarness()
        val project = File(work, "project").apply { mkdirs() }

        val first = run(classes, project, "3")
        assertEquals("the first process must die from the halt: ${first.output}", 9, first.exit)
        assertTrue("the first process must have run step 1: ${first.output}", first.output.contains("run s1"))
        assertFalse("the first process must not reach step 4: ${first.output}", first.output.contains("run s4"))
        val saved = requireNotNull(JobStore.load(project)) { "no state was saved before the kill" }
        assertEquals(
            "three steps must be finished on disk",
            listOf(StepStatus.DONE, StepStatus.DONE, StepStatus.DONE, StepStatus.WAITING, StepStatus.WAITING, StepStatus.WAITING),
            saved.steps.map { it.status },
        )

        // A brand-new process, no shared memory: only the folder is the same.
        val second = run(classes, project, "0")
        assertEquals("the resumed process failed: ${second.output}", 0, second.exit)
        assertFalse("the resumed job started over at s1: ${second.output}", second.output.contains("run s1"))
        assertFalse("the resumed job re-ran s3: ${second.output}", second.output.contains("run s3"))
        assertEquals(
            "the resumed job must run exactly the unfinished steps",
            listOf("run s4", "run s5", "run s6", "finished"),
            second.output.lines().map { it.trim() }.filter { it.isNotEmpty() },
        )
        val finished = requireNotNull(JobStore.load(project))
        assertTrue("the job must be marked finished", finished.finished)
        assertTrue("every step must be finished", finished.steps.all { it.complete })
    }

    private fun compileHarness(): File {
        val dir = File(requireNotNull(JvmBuildEnv.assetsRoot), "forge/tools")
        val compiler = dir.listFiles()?.firstOrNull { it.name.startsWith("kotlin-compiler-embeddable") }
            ?: error("no kotlin compiler jar in ${dir.path}")
        val stdlib = dir.listFiles()?.firstOrNull { it.name.startsWith("kotlin-stdlib") }
            ?: error("no kotlin stdlib jar in ${dir.path}")
        val annotations = dir.listFiles()?.firstOrNull { it.name.startsWith("annotations-") }
        val coroutines = dir.listFiles()?.firstOrNull { it.name.startsWith("kotlinx-coroutines-core") }
        val runtime = listOfNotNull(compiler, stdlib, coroutines, annotations)
            .joinToString(File.pathSeparator) { it.absolutePath }
        val sources = File(work, "harness").apply { mkdirs() }
        File(sources, "KillHarness.kt").writeText(harness)
        val classes = File(work, "harness-classes").apply { mkdirs() }
        // The shipped classes and their dependencies come from this test's own
        // classpath: the same bytes the app runs.
        val compile = execute(
            listOf(
                File(JvmBuildEnv.javaHome, "bin/java").absolutePath,
                "-cp", runtime,
                "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                "-no-stdlib", "-no-reflect",
                "-classpath", System.getProperty("java.class.path"),
                "-d", classes.absolutePath,
                File(sources, "KillHarness.kt").absolutePath,
            ),
        )
        assertEquals("the harness did not compile:\n${compile.output}", 0, compile.exit)
        return classes
    }

    private fun run(classes: File, project: File, haltAfter: String): StoreRestart.Run = execute(
        listOf(
            File(JvmBuildEnv.javaHome, "bin/java").absolutePath,
            "-cp", classes.absolutePath + File.pathSeparator + System.getProperty("java.class.path"),
            "host.vorv.appbuild.KillHarnessKt", project.absolutePath, haltAfter,
        ),
    )

    private fun execute(argv: List<String>): StoreRestart.Run {
        val process = ProcessBuilder(argv).redirectErrorStream(true).start()
        val text = process.inputStream.bufferedReader().readText().take(8_000)
        if (!process.waitFor(240, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            return StoreRestart.Run(-1, text + "\n(timed out)")
        }
        return StoreRestart.Run(process.exitValue(), text)
    }

    private val harness = """
        package host.vorv.appbuild

        import java.io.File

        fun main(args: Array<String>) {
            val project = File(args[0])
            val haltAfter = args[1].toIntOrNull() ?: 0
            val fresh = JobState(
                sentence = "make me a notes app",
                steps = listOf(
                    JobStep("s1", "one"), JobStep("s2", "two"), JobStep("s3", "three"),
                    JobStep("s4", "four"), JobStep("s5", "five"), JobStep("s6", "six")
                )
            )
            val cursor = JobCursor(project, JobStore.load(project) ?: fresh)
            var ran = 0
            while (true) {
                val step = cursor.next() ?: break
                val open = cursor.start(step)
                println("run " + step.id)
                cursor.finish(open, "did " + step.id)
                ran++
                if (haltAfter > 0 && ran >= haltAfter) Runtime.getRuntime().halt(9)
            }
            cursor.finishJob()
            println("finished")
        }
    """.trimIndent()
}
