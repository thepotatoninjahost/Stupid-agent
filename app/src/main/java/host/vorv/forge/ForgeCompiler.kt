package host.vorv.forge

import host.vorv.tools.Attempt
import kotlinx.coroutines.runInterruptible
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Compiles Kotlin and dexes it using the app's own toolchain: no Termux, no
 * shell, no user-visible path (docs/OWN-COMPUTER.md).
 *
 * The class is deliberately split from Android types so the whole pipeline
 * runs under a plain JVM in tests: the only integration points are the argv
 * built by [ToolchainArgs] and a [ProcessBuilder], both of which behave the
 * same on a desktop JVM and on the phone's bundled runtime.
 */
class ForgeCompiler(
    /** Prefix that starts the bundled JVM (`java`, or the `/system/bin/sh -c exec -a ...` wrapper). */
    private val javaCommand: List<String>,
    private val toolchainLibDir: File,
    private val androidJar: File?,
    private val workRoot: File,
    private val compileTimeoutMs: Long = 300_000,
    private val dexTimeoutMs: Long = 120_000,
    /**
     * A-46: the bytes about to be executed must match the APK's pinned
     * inventory. The default refuses everything, because a compiler that has
     * not been vouched for must not run; the caller that owns the payload
     * (`ForgeRuntime`) supplies the real check.
     */
    private val toolchainVerifier: (List<File>) -> List<String> = { files ->
        files.map { "no pinned inventory supplied for ${it.name}" }
    },
) {

    sealed interface Result {
        data class Ok(val dex: File, val classCount: Int, val elapsedMs: Long) : Result
        data class Failed(val stage: Stage, val detail: String) : Result
    }

    enum class Stage { COMPILE, DEX, OUTPUT }

    private val compilerClasspath: List<File> by lazy {
        ForgeJars.COMPILER_CLASSPATH.map { File(toolchainLibDir, it) }
    }

    private val d8Jar: File by lazy { File(toolchainLibDir, ForgeJars.D8) }

    /**
     * The compiler runs with `-no-stdlib`, so `kotlin.*` must be resolvable
     * from the *target* classpath as well — the app's own classes reference
     * it. Proven the hard way: without this, every patch fails at codegen
     * with "cannot access built-in declaration 'kotlin.Any'".
     */
    fun targetClasspathWithStdlib(targetClasspath: List<File>): List<File> {
        val stdlib = File(toolchainLibDir, ForgeJars.KOTLIN_STDLIB)
        val already = targetClasspath.any { it.isFile && it.name.startsWith("kotlin-stdlib") }
        return if (already || !stdlib.isFile) targetClasspath else targetClasspath + stdlib
    }

    /**
     * Problems that must stop execution: a file the args reference is absent,
     * or its bytes are not the ones the shipped inventory pins. Presence alone
     * is not evidence — filesDir is writable, so `isFile` proves nothing about
     * what will run.
     */
    fun toolchainProblems(): List<String> {
        val executed = compilerClasspath + d8Jar
        val missing = executed.filterNot { it.isFile }.map { "missing: ${it.name}" }
        if (missing.isNotEmpty()) return missing
        return toolchainVerifier(executed).map { "unverified: $it" }
    }

    suspend fun compileAndDex(
        runId: String,
        sources: List<File>,
        targetClasspath: List<File>,
        minApi: Int,
        /**
         * Jars whose classes go into the same dex as the compiled classes.
         * A standalone APK needs the Kotlin runtime inside its own classes.dex:
         * without it the app installs and crashes on first open with
         * ClassNotFoundException: kotlin.jvm.internal.Intrinsics. A patch for
         * this app's own process already has Kotlin from the host, so it leaves
         * this empty.
         */
        runtimeJarsInDex: List<File> = emptyList(),
    ): Result {
        if (sources.isEmpty()) return Result.Failed(Stage.COMPILE, "no source files")
        val missing = toolchainProblems()
        if (missing.isNotEmpty()) {
            return Result.Failed(Stage.COMPILE, "toolchain incomplete: ${missing.joinToString("; ")}")
        }
        val started = System.currentTimeMillis()
        val work = File(workRoot, runId)
        val classesDir = File(work, "classes")
        val dexDir = File(work, "dex")
        if (!classesDir.mkdirs() || !dexDir.mkdirs()) {
            return Result.Failed(Stage.COMPILE, "cannot create work dir under $workRoot")
        }

        val compile = exec(
            ToolchainArgs.kotlincCommand(
                javaCommand = javaCommand,
                compilerClasspath = compilerClasspath,
                targetClasspath = targetClasspathWithStdlib(targetClasspath),
                outputDir = classesDir,
                sources = sources,
            ),
            work,
            compileTimeoutMs,
        )
        if (compile.timedOut) {
            return Result.Failed(Stage.COMPILE, "kotlinc exceeded ${compileTimeoutMs} ms")
        }
        if (compile.exitCode != 0) {
            // kotlinc has printed its diagnostics on stdout as well as stderr
            // across versions. Reading only stderr turned a real
            // "e: …/Screens.kt:4: expecting ')'" into "kotlinc exit 1", so the
            // repair step had no file to fix and stopped the job.
            val diagnostics = (compile.stdout + "\n" + compile.stderr).trim()
            return Result.Failed(
                Stage.COMPILE,
                diagnostics.ifBlank { "kotlinc exit ${compile.exitCode}" },
            )
        }

        val classFiles = classesDir.walkTopDown().filter { it.isFile && it.extension == "class" }.toList()
        if (classFiles.isEmpty()) {
            return Result.Failed(Stage.COMPILE, "kotlinc produced no .class files")
        }

        val missingRuntime = runtimeJarsInDex.filterNot { it.isFile }
        if (missingRuntime.isNotEmpty()) {
            return Result.Failed(
                Stage.DEX,
                "runtime jar missing from the dex: ${missingRuntime.joinToString { it.name }}",
            )
        }
        val runtimeJars = runtimeJarsInDex
        val dex = exec(
            ToolchainArgs.d8Command(
                javaCommand = javaCommand,
                d8Jar = d8Jar,
                classFiles = classFiles + runtimeJars,
                outputDir = dexDir,
                minApi = minApi,
                androidJar = androidJar,
            ),
            work,
            dexTimeoutMs,
        )
        if (dex.timedOut) {
            return Result.Failed(Stage.DEX, "d8 exceeded ${dexTimeoutMs} ms")
        }
        if (dex.exitCode != 0) {
            return Result.Failed(Stage.DEX, dex.stderr.ifBlank { "d8 exit ${dex.exitCode}" })
        }

        val out = File(dexDir, "classes.dex")
        if (!out.isFile || out.length() == 0L) {
            return Result.Failed(Stage.OUTPUT, "d8 reported success but produced no classes.dex")
        }
        return Result.Ok(out, classFiles.size, System.currentTimeMillis() - started)
    }

    private class ExecOutcome(val exitCode: Int, val stdout: String, val stderr: String, val timedOut: Boolean)

    /**
     * Runs argv directly (never through a shell). Output is drained
     * concurrently and capped: a compiler that prints a megabyte of errors
     * must not be able to grow the runtime's heap.
     */
    private suspend fun exec(argv: List<String>, cwd: File, timeoutMs: Long): ExecOutcome {
        val pb = ProcessBuilder(argv).directory(cwd)
        val process = pb.start()
        process.outputStream.close()
        // #82: CompilerOutput reads under the same monitor as its appends.
        // A plain StringBuilder read could race a drainer that is still
        // flushing (torn text, or an exception out of toString()).
        val out = CompilerOutput(OUTPUT_CAP)
        val err = CompilerOutput(OUTPUT_CAP)
        val t1 = Thread { drain(process.inputStream.bufferedReader(), out) }.apply {
            isDaemon = true; name = "forge-compiler-stdout"; start()
        }
        val t2 = Thread { drain(process.errorStream.bufferedReader(), err) }.apply {
            isDaemon = true; name = "forge-compiler-stderr"; start()
        }
        try {
            // #42: the wait must be interruptible, and the child must die on
            // cancellation. Blocking waitFor() ignored withTimeout, so a
            // 15-minute heal could leave a 10-minute kotlinc running on the
            // phone with nobody waiting for it.
            val finished = runInterruptible { process.waitFor(timeoutMs, TimeUnit.MILLISECONDS) }
            if (!finished) {
                process.destroyForcibly()
                process.waitFor(5, TimeUnit.SECONDS)
            }
            t1.join(2_000)
            t2.join(2_000)
            // A drainer that outlived the join would otherwise be read while
            // still appending. Close its pipe and wait for a definite end
            // first; the output already collected is kept.
            if (t1.isAlive || t2.isAlive) {
                Attempt.of("closing the compiler's output pipe") { process.inputStream.close() }
                Attempt.of("closing the compiler's error pipe") { process.errorStream.close() }
                t1.join(1_000)
                t2.join(1_000)
            }
            return ExecOutcome(
                exitCode = if (finished) process.exitValue() else -1,
                stdout = out.text(),
                stderr = err.text(),
                timedOut = !finished,
            )
        } finally {
            if (process.isAlive) {
                process.destroyForcibly()
                process.waitFor(5, TimeUnit.SECONDS)
            }
        }
    }

    private fun drain(reader: java.io.Reader, sink: CompilerOutput) {
        val buf = CharArray(4_096)
        try {
            while (true) {
                val n = reader.read(buf)
                if (n < 0) break
                sink.append(buf, n)
            }
        } catch (_: java.io.IOException) {
            // Process died mid-read; the exit code already carries the verdict.
        } finally {
            runCatching { reader.close() }
        }
    }

    private companion object {
        const val OUTPUT_CAP = 16_384
    }
}

/**
 * #82: the compiler's drained output. Appends and [text] share one monitor, so
 * a snapshot can never race an append (a StringBuilder read could throw or
 * return torn text while a drainer was still writing). The character cap is
 * enforced here, where it cannot be forgotten by a call site.
 */
internal class CompilerOutput(private val cap: Int) {
    private val chars = StringBuilder()

    @Synchronized
    fun append(buf: CharArray, n: Int) {
        if (chars.length < cap) chars.append(buf, 0, n)
    }

    @Synchronized
    fun text(): String = chars.toString()
}
