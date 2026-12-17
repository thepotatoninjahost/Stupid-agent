package host.vorv.forge

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * #82: the drain threads were joined for at most 2 s and their StringBuilder
 * was then read without the lock, so a compiler still flushing could have its
 * error text torn (or throw).
 *
 * The concurrency test below drives the buffer itself — the object the race is
 * about. The pipe test drives the REAL exec path with a child that keeps the
 * pipes open; it is a regression guard for the close-and-join behaviour (the
 * JVM closes a process's pipes when the process exits, so this path alone
 * cannot reproduce the old append/read race).
 */
class ForgeCompilerDrainTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val jars = listOf(
        "kotlin-compiler-embeddable-2.4.21.jar",
        "kotlin-stdlib-2.4.21.jar",
        "kotlinx-coroutines-core-jvm-1.11.0.jar",
        "annotations-26.0.2.jar",
        "d8.jar",
    )

    @Test
    fun `a pipe that outlives the compiler does not leave a drain thread behind`() {
        val libs = tmp.newFolder("libs")
        jars.forEach { File(libs, it).writeText("payload") }
        val fakeJava = File(tmp.root, "fake-java").apply {
            // The shell exits at once; the background child keeps stderr open,
            // so the drain thread is still blocked when exec joins.
            writeText("#!/bin/sh\n( sleep 5 ) &\necho boom >&2\nexit 1\n")
            setExecutable(true)
        }
        val compiler = ForgeCompiler(
            javaCommand = listOf(fakeJava.absolutePath),
            toolchainLibDir = libs,
            androidJar = null,
            workRoot = tmp.newFolder("work"),
            compileTimeoutMs = 10_000,
            dexTimeoutMs = 10_000,
            toolchainVerifier = { emptyList() },
        )

        val result = runBlocking {
            compiler.compileAndDex("drain-run", listOf(File("S.kt")), emptyList(), 31)
        }

        assertTrue(result is ForgeCompiler.Result.Failed)
        assertEquals(
            "the error text must survive the pipe being closed underneath it",
            "boom",
            (result as ForgeCompiler.Result.Failed).detail.trim(),
        )
        // The drain thread is closed by exec; give it a moment to unwind before
        // calling it leaked. A thread that really outlives the compile stays
        // alive for the child's 5 s sleep, far past this window.
        fun drainThreads() = Thread.getAllStackTraces().keys.filter {
            it.isAlive && it.name.startsWith("forge-compiler-")
        }
        val deadline = System.nanoTime() + 2_000_000_000L
        var leaked = drainThreads()
        while (leaked.isNotEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(10)
            leaked = drainThreads()
        }
        assertTrue("exec must not return with a drain thread still running: $leaked", leaked.isEmpty())
        assertFalse("the compiler must not be reported as successful", result is ForgeCompiler.Result.Ok)
    }

    /**
     * The race #82 records: reading the drained text while another thread is
     * still appending. A synchronized snapshot can never throw or lose what it
     * already showed; the old StringBuilder read could do both.
     */
    @Test
    fun `reading the drained output while it is appended cannot tear`() {
        val out = CompilerOutput(Int.MAX_VALUE)
        val done = java.util.concurrent.atomic.AtomicBoolean(false)
        var thrown: Throwable? = null
        val chunk = CharArray(64) { 'x' }
        val writer = Thread {
            try {
                repeat(300_000) { out.append(chunk, chunk.size) }
            } catch (t: Throwable) {
                thrown = t
            } finally {
                done.set(true)
            }
        }.apply { name = "compiler-output-writer"; start() }

        var last = 0
        while (!done.get()) {
            val snapshot = out.text()
            assertTrue("a snapshot must never shrink: $last -> ${snapshot.length}", snapshot.length >= last)
            last = snapshot.length
        }
        writer.join()
        assertTrue("the writer must not fail: $thrown", thrown == null)
        assertEquals(64L * 300_000L, out.text().length.toLong())
    }
}
