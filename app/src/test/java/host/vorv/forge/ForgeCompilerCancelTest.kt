package host.vorv.forge

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * #42: the total heal budget can cancel a compile. Blocking waitFor() ignored
 * that cancellation, so kotlinc kept running on the phone with nobody waiting
 * for it. The child must be dead when the coroutine that started it is gone.
 */
class ForgeCompilerCancelTest {

    @Test
    fun `cancelling a compile kills the compiler process`() {
        runBlocking {
        val dir = Files.createTempDirectory("forge-cancel").toFile()
        val pidFile = File(dir, "pid.txt")
        val fakeJava = File(dir, "fake-java").apply {
            // exec makes the recorded pid the sleeping process itself, so
            // destroyForcibly cannot leave a sleep orphan behind the shell.
            writeText("#!/bin/sh\necho \$\$ > '${pidFile.absolutePath}'\nexec sleep 60\n")
            assertTrue(setExecutable(true))
        }
        listOf(
            "kotlin-compiler-embeddable-2.4.21.jar",
            "kotlin-stdlib-2.4.21.jar",
            "kotlinx-coroutines-core-jvm-1.11.0.jar",
            "annotations-26.0.2.jar",
            "d8.jar",
        ).forEach { File(dir, it).writeText("x") }

        val compiler = ForgeCompiler(
            javaCommand = listOf(fakeJava.absolutePath),
            toolchainLibDir = dir,
            androidJar = null,
            workRoot = File(dir, "work"),
            compileTimeoutMs = 60_000,
            dexTimeoutMs = 60_000,
            toolchainVerifier = { emptyList() },
        )
        val source = File(dir, "S.kt").apply { writeText("class S") }
        val job = launch(Dispatchers.IO) {
            compiler.compileAndDex("run", listOf(source), emptyList(), minApi = 31)
        }

        var waited = 0
        while (!pidFile.isFile && waited < 5_000) {
            delay(50)
            waited += 50
        }
        assertTrue("the fake compiler never started", pidFile.isFile)
        val pid = pidFile.readText().trim().toLong()

        job.cancelAndJoin()

        var alive = true
        waited = 0
        while (alive && waited < 5_000) {
            alive = ProcessHandle.of(pid).map { it.isAlive }.orElse(false)
            if (alive) {
                delay(50)
                waited += 50
            }
        }
        assertFalse("the compiler process survived cancellation", alive)
        dir.deleteRecursively()
        }
    }
}
