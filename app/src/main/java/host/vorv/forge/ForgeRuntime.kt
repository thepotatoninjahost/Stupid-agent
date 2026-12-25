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
        androidJar.isFile && kotlinCompilerJar.isFile && forgeJvmLayoutProblems(home) == null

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
                    // The launchers stay in nativeLibraryDir (Android forbids
                    // executing app-home files) but libjli finds the JVM home
                    // from realpath(argv[0]): <home>/bin/<tool> must exist and
                    // be a real file, so a copy of each launcher lives here.
                    // Only the JVM's own libraries move into the home; the
                    // APK's other native libs (GenieX/QNN, ~300 MB) have no
                    // business there.
                    for ((from, to) in forgeJvmNativeCopies(File(context.applicationInfo.nativeLibraryDir), dir)) {
                        to.parentFile?.mkdirs()
                        from.copyTo(to, overwrite = true)
                    }
                },
                verify = { dir -> forgeJvmLayoutProblems(dir) },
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
        File(context.filesDir, "forge/tmp").mkdirs()
        return forgeToolArgv(
            nativeLibraryDir = File(context.applicationInfo.nativeLibraryDir),
            home = home,
            name = name,
            args = args.toList(),
        )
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

/** The launchers the JDK ships: java, javac, jar and keytool. */
private val JVM_LAUNCHERS = listOf("java", "javac", "jar", "keytool")

/**
 * Runs `a0="$1"; shift; exec -a "$a0" "$@"` (mksh, Android's /system/bin/sh).
 *
 * Android refuses to execve a file in the app's home directory, so the
 * launcher must stay in nativeLibraryDir. But libjli derives java.home from
 * realpath(argv[0]) two directories up, so started as
 * `.../lib/arm64/libforge-java.so` it looked for a JDK in `/data/app/.../lib`
 * and never found lib/jvm.cfg. Passing argv[0] = <files>/forge/jvm/bin/java
 * (a plain copy of the launcher, never executed) makes libjli resolve the
 * right home. ProcessBuilder cannot set argv[0], and this shell builtin can;
 * every argument after the executable stays a separate argv element, so no
 * path is ever parsed as shell syntax.
 */
internal const val EXEC_WITH_ARGV0 = "a0=\"\$1\"; shift; exec -a \"\$a0\" \"\$@\""

/**
 * Argv for a bundled JDK launcher. Pure so the exact command line can be
 * pinned by unit tests without Android.
 *
 * `-XX:-UseBlockZeroing` is always passed: HotSpot's AArch64
 * `is_zva_enabled()` accepts _zva_length == 0 (DC ZVA prohibited, as on an
 * x86_64 emulator's ARM translation), then generates `andr(..., -1)`, which
 * aborts with "Field too big for insn" during startup. The javac/jar/keytool
 * launchers take JVM options only through -J.
 */
internal fun forgeToolArgv(
    nativeLibraryDir: File,
    home: File,
    name: String,
    args: List<String>,
): List<String> {
    val exe = File(nativeLibraryDir, "libforge-$name.so")
    require(exe.isFile) { "this build has no $name" }
    val argv0 = File(home, "bin/$name")
    val tmp = File(home.parentFile ?: home, "tmp")
    val jvmOpts = if (name == "java") {
        listOf(
            "-XX:-UseBlockZeroing",
            "-Djava.home=${home.absolutePath}",
            "-Djava.io.tmpdir=${tmp.absolutePath}",
        )
    } else {
        listOf(
            "-J-XX:-UseBlockZeroing",
            "-J-Djava.io.tmpdir=${tmp.absolutePath}",
        )
    }
    return listOf(
        "/system/bin/sh",
        "-c",
        EXEC_WITH_ARGV0,
        "vorv-$name",
        argv0.absolutePath,
        exe.absolutePath,
    ) + jvmOpts + args
}

/** Libraries in the payload that the bundled JDK loads at runtime. */
private val JVM_NATIVE_LIBS = listOf(
    "libjava.so", "libjimage.so", "libjli.so", "libnet.so", "libnio.so",
    "libverify.so", "libzip.so", "libmanagement.so", "libmanagement_ext.so",
    "libmanagement_agent.so", "libinstrument.so", "libattach.so", "librmi.so",
    "libprefs.so", "libjaas.so", "libj2pkcs11.so", "libsyslookup.so", "libextnet.so",
    "libandroid-shmem.so", "libandroid-spawn.so", "libc++_shared.so",
)

/**
 * Which file in nativeLibraryDir goes where in the JVM home. Pure, so the
 * copy list can be pinned by a unit test. libjvm.so must sit in lib/server
 * (jvm.cfg says `-server KNOWN` and libjli looks there); its dependencies sit
 * in lib/, which libjvm reaches through its $ORIGIN/.. runpath.
 */
internal fun forgeJvmNativeCopies(nativeLibraryDir: File, home: File): List<Pair<File, File>> {
    val out = ArrayList<Pair<File, File>>()
    for (tool in JVM_LAUNCHERS) {
        val lib = File(nativeLibraryDir, "libforge-$tool.so")
        if (lib.isFile) out += lib to File(home, "bin/$tool")
    }
    for (name in JVM_NATIVE_LIBS) {
        val lib = File(nativeLibraryDir, name)
        if (lib.isFile) out += lib to File(home, "lib/$name")
    }
    val jvm = File(nativeLibraryDir, "libjvm.so")
    if (jvm.isFile) out += jvm to File(home, "lib/server/libjvm.so")
    return out
}

/**
 * What the JVM home must contain for the launcher to boot: HotSpot reads
 * lib/modules, lib/jvm.cfg and lib/libjimage.so, and libjli resolves the home
 * from bin/java. A payload missing any of these is refused at provision time
 * instead of failing later inside the build with a JVM crash.
 */
internal fun forgeJvmLayoutProblems(dir: File): String? {
    if (!File(dir, "lib/modules").isFile) return "payload incomplete: the JVM image (lib/modules) is missing"
    if (!File(dir, "lib/jvm.cfg").isFile) return "payload incomplete: lib/jvm.cfg is missing"
    if (!File(dir, "lib/jrt-fs.jar").isFile) return "payload incomplete: lib/jrt-fs.jar is missing"
    if (!File(dir, "lib/tzdb.dat").isFile) return "payload incomplete: lib/tzdb.dat is missing"
    if (!File(dir, "bin/java").isFile) return "payload incomplete: bin/java is missing"
    return null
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
