package host.vorv.forge

import java.io.File

/**
 * The build tools [PhoneBuilder] uses, kept behind an interface so the exact
 * same builder can run in a JVM test.
 *
 * On the phone this is [ForgeRuntime]: the payload jars from the app's own
 * files, started through the `libforge-*.so` launchers. A JVM test cannot
 * start those (they are ARM libraries), so the test supplies its own
 * implementation that runs the real payload jars with the machine's `java`.
 * The builder code, the argv, the packing, the signing and the verification
 * are the production ones either way.
 */
interface ForgeToolchain {
    /** Root the tools are started against (`-Djava.home`). */
    val home: File

    /** Directory holding android.jar, d8.jar, apksigner.jar and the compiler. */
    val toolsDir: File

    val androidJar: File
    val d8Jar: File
    val apksignerJar: File

    /** Argv for a payload tool (`java`, `keytool`), executable first. */
    fun tool(name: String, vararg args: String): List<String>

    /** Runs one tool to completion, a timeout, or cancellation. */
    suspend fun exec(argv: List<String>, timeoutMs: Long = 300_000): ForgeRuntime.Exec

    /** Makes sure the jars exist and are the pinned ones before anything runs. */
    suspend fun provision(): Result<File>

    /** Problems with [files] according to the shipped inventory; empty is good. */
    fun verifyToolchain(files: List<File>): List<String>
}

/**
 * The JVM image's module file. The payload layout used here keeps it at
 * `jvm/modules`; ForgeRuntime's provisioning used to copy it under `lib/`.
 * Both are accepted, because a build that refuses to run over a directory
 * name is not safer, only broken.
 */
internal fun jvmModules(dir: File): File? =
    File(dir, "lib/modules").takeIf { it.isFile } ?: File(dir, "modules").takeIf { it.isFile }
