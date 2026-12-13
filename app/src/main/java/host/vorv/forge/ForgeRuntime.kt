package host.vorv.forge

import android.content.Context
import host.vorv.util.CappedOutput
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * The Java runtime Vorv carries inside itself.
 *
 * Turning source into an installable app needs `javac`, a dexer and a signer,
 * and all three are Java programs on a phone that has no Java. So one travels
 * with the app: pinned by sha256 in tools/forge/runtime-manifest.json, unpacked
 * into Vorv's own storage on first use.
 *
 * Android refuses to execute files an app wrote. The way through is the one the
 * platform provides: payload launchers are packaged as native libraries, so the
 * installer unpacks them into `nativeLibraryDir`, a read-only executable
 * location, and that is what gets started.
 */
class ForgeRuntime(private val context: Context) : ForgeToolchain {

    override val home: File get() = File(context.filesDir, "forge/jvm")

    /** Jars shipped with the payload: the Android API, the dexer, the signer. */
    override val toolsDir: File get() = File(context.filesDir, "forge/tools")

    override val androidJar: File get() = File(toolsDir, ForgeJars.ANDROID)
    override val d8Jar: File get() = File(toolsDir, ForgeJars.D8)
    override val apksignerJar: File get() = File(toolsDir, ForgeJars.APKSIGNER)

    private val launcher: File
        get() = File(context.applicationInfo.nativeLibraryDir, "libforge-java.so")

    fun isAvailable(): Boolean = launcher.isFile

    /** The Kotlin compiler self-repair needs, shipped in the same payload. */
    val kotlinCompilerJar: File get() = File(toolsDir, ForgeJars.KOTLIN_COMPILER)

    fun isProvisioned(): Boolean =
        androidJar.isFile && kotlinCompilerJar.isFile && jvmModules(home) != null

    private val stamp: File get() = File(context.filesDir, "forge/payload")

    override suspend fun provision(): Result<File> = provisionPayload(null)

    suspend fun provisionPayload(payloadRevision: String? = null): Result<File> = withContext(Dispatchers.IO) {
        // #79: the revision used to be a hardcoded constant, so a repackaged
        // payload that forgot to bump it was never re-extracted and the old
        // jars kept running. The shipped inventory IS the payload's identity:
        // any change to the files it pins changes this revision.
        val revision = payloadRevision ?: shippedRevision(readManifest())
        if (!isAvailable()) {
            return@withContext Result.failure(
                IllegalStateException(
                    "This build carries no Java runtime. Package it with " +
                        "tools/forge/fetch-runtime.sh, then rebuild Vorv.",
                ),
            )
        }
        if (stamp.isFile && stamp.readText().trim() == revision && isProvisioned()) {
            return@withContext Result.success(home)
        }
        try {
            // #77: the runtime used to be deleted before the payload was copied,
            // so a failed or killed copy left the app with no Java at all and
            // nothing to roll back to. Build the new runtime in a sibling
            // folder and swap it in only after it is complete and checked.
            val staged = stageAndSwap(
                home = home,
                stage = File(context.filesDir, "forge/jvm.new"),
                populate = { dir ->
                    copyAssets("forge/jvm", dir)
                    val libDir = File(dir, "lib").apply { mkdirs() }
                    File(libDir, "server").mkdirs()
                    File(context.applicationInfo.nativeLibraryDir)
                        .listFiles { f -> f.name.endsWith(".so") && !f.name.startsWith("libforge-") }
                        ?.forEach { lib ->
                            val target =
                                if (lib.name == "libjvm.so") File(libDir, "server/${lib.name}")
                                else File(libDir, lib.name)
                            lib.copyTo(target, overwrite = true)
                        }
                },
                verify = { dir ->
                    if (jvmModules(dir) != null) null
                    else "payload incomplete: the JVM image (modules) is missing"
                },
            )
            staged.exceptionOrNull()?.let { return@withContext Result.failure(it) }

            toolsDir.mkdirs()
            copyAssets("forge/tools", toolsDir)

            if (!androidJar.isFile || !d8Jar.isFile || !apksignerJar.isFile) {
                return@withContext Result.failure(
                    IllegalStateException(
                        "payload incomplete: android.jar, d8.jar, apksigner.jar or the Kotlin " +
                            "compiler is missing — repackage with tools/forge/fetch-runtime.sh",
                    ),
                )
            }
            stamp.parentFile?.mkdirs()
            stamp.writeText(revision)
            Result.success(home)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * A-46: the compiler, dexer, signer and JVM image this app executes are
     * writable copies in filesDir, so a replaced jar would run with the app's
     * own privileges. `isFile` is not evidence that the bytes are the ones the
     * APK shipped; the build-time inventory is. [files] are checked against
     * `forge/toolchain.manifest`, and a build that ships no inventory fails
     * closed rather than trusting whatever is on disk.
     */
    override fun verifyToolchain(files: List<File>): List<String> {
        val text = try {
            context.assets.open("forge/toolchain.manifest").bufferedReader().use { it.readText() }
        } catch (e: java.io.IOException) {
            return listOf("this build ships no toolchain.manifest — nothing can vouch for the payload")
        }
        val parsed = ToolchainManifest.parse(text)
        if (parsed is ToolchainManifest.Parsed.Invalid) {
            return listOf("toolchain.manifest is invalid: ${parsed.reason}")
        }
        val entries = (parsed as ToolchainManifest.Parsed.Ok).entries
        return ToolchainManifest.verifyFiles(
            entries,
            File(context.filesDir, "forge"),
            files,
            ToolchainManifest::sha256,
        )
    }

    /** Argv for a payload tool (`java`, `javac`, `jar`, `keytool`). */
    override fun tool(name: String, vararg args: String): List<String> {
        val exe = File(context.applicationInfo.nativeLibraryDir, "libforge-$name.so")
        require(exe.isFile) { "this build has no $name" }
        val tmp = File(context.filesDir, "forge/tmp").apply { mkdirs() }
        return listOf(exe.absolutePath, "-Djava.home=${home.absolutePath}", "-Djava.io.tmpdir=${tmp.absolutePath}") +
            args.toList()
    }

    /**
     * Runs a payload tool to completion; returns exit code and merged output.
     *
     * The output is drained on its own thread: reading it inline blocked on the
     * process's stdout, so a tool that hung before printing anything also hung
     * this call and the timeout below never got a chance to fire.
     */
    /**
     * Runs one tool to completion, a tool-budget timeout, or cancellation.
     *
     * A-74: this used to block in `waitFor(timeoutMs)`, which ignores
     * coroutine cancellation, so STOP (and the kernel's 600 s cap) was
     * observed only after the step returned — or after all five steps, whose
     * budgets summed to 1,320 s. It now waits in short slices and checks the
     * caller's job between them; a cancelled build kills the child process.
     */
    override suspend fun exec(argv: List<String>, timeoutMs: Long): Exec = withContext(Dispatchers.IO) {
        val started = System.currentTimeMillis()
        val process = ProcessBuilder(argv).redirectErrorStream(true).start()
        // L-12: the cap holds per CHARACTER, not per line — see CappedOutput.
        val output = CappedOutput(MAX_OUTPUT)
        val drain = Thread {
            try {
                process.inputStream.bufferedReader().forEachLine { line -> output.appendLine(line) }
            } catch (_: java.io.IOException) {
                // Process died mid-read; the exit code carries the verdict.
            }
        }.apply { isDaemon = true; start() }

        try {
            val deadline = started + timeoutMs
            while (!process.waitFor(POLL_MS, TimeUnit.MILLISECONDS)) {
                currentCoroutineContext().ensureActive()
                if (System.currentTimeMillis() >= deadline) {
                    process.destroyForcibly()
                    process.waitFor(5, TimeUnit.SECONDS)
                    drain.join(1_000)
                    return@withContext Exec(-1, output.text(), System.currentTimeMillis() - started, timedOut = true)
                }
            }
        } catch (e: CancellationException) {
            process.destroyForcibly()
            throw e
        } catch (e: InterruptedException) {
            process.destroyForcibly()
            throw CancellationException("the build was interrupted").also { it.initCause(e) }
        }
        drain.join(2_000)
        Exec(process.exitValue(), output.text(), System.currentTimeMillis() - started, timedOut = false)
    }

    data class Exec(val exitCode: Int, val output: String, val ms: Long, val timedOut: Boolean) {
        val ok: Boolean get() = exitCode == 0 && !timedOut
        fun tail(lines: Int = 4): String = output.trim().lines().takeLast(lines).joinToString(" | ")
    }

    /** The APK's own inventory; null when this build ships none. */
    private fun readManifest(): String? = try {
        context.assets.open("forge/toolchain.manifest").bufferedReader().use { it.readText() }
    } catch (e: java.io.IOException) {
        null
    }

    private fun copyAssets(assetPath: String, dest: File) = copyAssetTree(
        assetPath,
        dest,
        list = { context.assets.list(it) },
        open = { context.assets.open(it) },
    )

    private companion object {
        const val MAX_OUTPUT = 4000
        /** A-74: how often a running tool checks for cancellation. */
        const val POLL_MS = 250L
    }
}

/**
 * #79: the payload's revision is derived from its shipped inventory, not from
 * a constant a repackager has to remember to bump. null/blank means this build
 * ships no inventory, which is itself a distinct revision.
 */
internal fun shippedRevision(manifestText: String?): String {
    if (manifestText.isNullOrBlank()) return "no-manifest"
    val digest = java.security.MessageDigest.getInstance("SHA-256")
        .digest(manifestText.toByteArray(Charsets.UTF_8))
    return "manifest-" + digest.joinToString("") { "%02x".format(it) }.take(16)
}

/**
 * #78: AssetManager.list() returns an empty array for BOTH a file and an empty
 * directory, and the old code then opened every empty listing as a file — an
 * empty directory in the assets tree threw FileNotFoundException out of
 * provision(). This walks the tree with injectable list/open so the directory
 * case is testable without an APK; production passes AssetManager.
 */
internal fun copyAssetTree(
    assetPath: String,
    dest: File,
    list: (String) -> Array<String>?,
    open: (String) -> java.io.InputStream,
) {
    val children = list(assetPath).orEmpty()
    if (children.isEmpty()) {
        dest.parentFile?.mkdirs()
        val input = try {
            open(assetPath)
        } catch (e: java.io.FileNotFoundException) {
            // An empty directory, not a file. A genuinely missing asset also
            // lands here; the caller's provision-time verification refuses it
            // by name (lib/modules, android.jar, …), so it cannot pass silently.
            dest.mkdirs()
            return
        }
        input.use { source ->
            dest.outputStream().use { output -> source.copyTo(output) }
        }
        return
    }
    dest.mkdirs()
    for (child in children) copyAssetTree("$assetPath/$child", File(dest, child), list, open)
}

/**
 * #77 — builds a directory somewhere else and only then moves it over the live
 * one, so an interrupted payload copy cannot destroy the runtime that was
 * already there.
 *
 * [populate] fills a fresh staging directory; [verify] returns null when the
 * staged runtime is usable, or the sentence to fail with. The live directory is
 * untouched until the copy is complete and verified. The swap is two renames
 * with no I/O between them, and if the second one fails the previous runtime is
 * put back. A process killed between the renames leaves the previous runtime at
 * `<home>.old`, which the next call restores before doing anything else.
 */
internal fun stageAndSwap(
    home: File,
    stage: File,
    populate: (File) -> Unit,
    verify: (File) -> String?,
): Result<Unit> {
    val old = File(home.parentFile ?: home, home.name + ".old")
    if (!home.exists() && old.isDirectory) old.renameTo(home)

    stage.deleteRecursively()
    if (!stage.mkdirs()) {
        return Result.failure(IllegalStateException("could not create ${stage.path}"))
    }
    try {
        populate(stage)
        verify(stage)?.let { reason ->
            stage.deleteRecursively()
            return Result.failure(IllegalStateException(reason))
        }
        old.deleteRecursively()
        if (home.exists() && !home.renameTo(old)) {
            stage.deleteRecursively()
            return Result.failure(IllegalStateException("could not move the previous runtime aside: ${home.path}"))
        }
        if (!stage.renameTo(home)) {
            // A failed install must not leave the app with no runtime at all.
            if (old.exists()) old.renameTo(home)
            stage.deleteRecursively()
            return Result.failure(IllegalStateException("could not move the new runtime into place: ${home.path}"))
        }
        old.deleteRecursively()
        return Result.success(Unit)
    } catch (e: Exception) {
        stage.deleteRecursively()
        return Result.failure(e)
    }
}
