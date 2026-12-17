package host.vorv.appbuild

import host.vorv.forge.ForgeRuntime
import host.vorv.forge.ForgeToolchain
import host.vorv.forge.ToolchainManifest
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * The payload's own jars, run with the test machine's `java`.
 *
 * The phone starts these through `libforge-*.so` launchers, which are ARM
 * libraries and cannot run here. Everything else is the production bytes: the
 * same android.jar, d8.jar, apksigner.jar, kotlin compiler and template, and
 * the same inventory check against `forge/toolchain.manifest`. Only the way a
 * process is started differs, and the test says so.
 */
internal class JvmToolchain(
    private val payloadRoot: File,
    private val javaHome: File,
    private val manifest: File,
) : ForgeToolchain {

    override val home: File get() = javaHome
    override val toolsDir: File get() = File(payloadRoot, "tools")
    override val androidJar: File get() = File(toolsDir, "android.jar")
    override val d8Jar: File get() = File(toolsDir, "d8.jar")
    override val apksignerJar: File get() = File(toolsDir, "apksigner.jar")

    override fun tool(name: String, vararg args: String): List<String> =
        listOf(File(javaHome, "bin/$name").absolutePath) + args

    override suspend fun provision(): Result<File> = Result.success(home)

    /** The real inventory check. The JVM image is the payload's `jvm/lib/modules`. */
    override fun verifyToolchain(files: List<File>): List<String> {
        val parsed = ToolchainManifest.parse(manifest.readText())
        if (parsed is ToolchainManifest.Parsed.Invalid) return listOf(parsed.reason)
        val entries = (parsed as ToolchainManifest.Parsed.Ok).entries
        val mapped = files.map { f ->
            if (f.name == "modules") File(payloadRoot, "jvm/lib/modules") else f
        }
        return ToolchainManifest.verifyFiles(entries, payloadRoot, mapped, ToolchainManifest::sha256)
    }

    override suspend fun exec(argv: List<String>, timeoutMs: Long): ForgeRuntime.Exec {
        val started = System.currentTimeMillis()
        val process = ProcessBuilder(argv)
            .directory(payloadRoot)
            .redirectErrorStream(true)
            .start()
        val output = StringBuilder()
        val drain = Thread {
            try {
                process.inputStream.bufferedReader().forEachLine { line ->
                    if (output.length < 16_000) output.appendLine(line)
                }
            } catch (_: java.io.IOException) {
                // The exit code carries the verdict.
            }
        }.apply { isDaemon = true; start() }
        val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!finished) process.destroyForcibly()
        drain.join(2_000)
        return ForgeRuntime.Exec(
            if (finished) process.exitValue() else -1,
            output.toString(),
            System.currentTimeMillis() - started,
            timedOut = !finished,
        )
    }
}

/** Where the payload, the JDK and the generated inventory are, or null. */
internal object JvmBuildEnv {
    val assetsRoot: File? = listOf(File("src/main/assets"), File("app/src/main/assets"))
        .firstOrNull {
            File(it, "forge/tools/android.jar").isFile && File(it, "forge/template.apk").isFile
        }

    val javaHome: File = File(System.getProperty("java.home"))

    val manifest: File? = listOf(
        File("build/generated/forge/assets/forge/toolchain.manifest"),
        File("app/build/generated/forge/assets/forge/toolchain.manifest"),
    ).firstOrNull { it.isFile }

    /** Null when this machine cannot run the real build, with the reason. */
    fun skipReason(): String? {
        if (assetsRoot == null) return "the forge payload is not in this tree"
        if (manifest == null) return "the generated toolchain.manifest is not in this tree"
        if (!File(javaHome, "bin/java").canExecute()) return "no java executable at $javaHome"
        return null
    }

    fun toolchain(): JvmToolchain {
        val root = requireNotNull(assetsRoot) { "payload missing" }
        return JvmToolchain(File(root, "forge"), javaHome, requireNotNull(manifest))
    }
}
