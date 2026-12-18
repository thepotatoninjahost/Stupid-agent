package host.vorv.forge

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.SecureRandom
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Turns a folder of Java source into a signed, installable APK, on the phone.
 *
 * The pipeline is the one the Android SDK uses, only with Vorv's own copies of
 * each tool: javac compiles against the Android API jar, d8 turns the class
 * files into classes.dex, that dex replaces the placeholder inside a
 * resource-free template APK, and apksigner signs the result.
 *
 * The template exists so resources never have to be compiled on the device:
 * its manifest, label and launcher activity are already built. An app built
 * here therefore starts at `host.vorv.app.Main` and builds its screen in code.
 */
class PhoneBuilder internal constructor(
    private val runtime: ForgeToolchain,
    private val openAsset: (String) -> InputStream,
    private val cacheDir: File,
    private val signingDir: File,
) {

    /** The production builder: the app's own payload, through its launchers. */
    constructor(context: Context, runtime: ForgeRuntime) : this(
        runtime,
        { path -> context.assets.open(path) },
        context.cacheDir,
        File(context.filesDir, "forge"),
    )

    data class Build(
        val ok: Boolean,
        val apk: File?,
        val steps: List<String>,
        val error: String?,
        /** The id and label the manifest now carries, when a build got that far. */
        val packageName: String? = null,
        val label: String? = null,
        val sha256: String? = null,
        val bytes: Long = 0L,
        /** The project file the failure names, when it is the model's to fix. */
        val failureFile: String? = null,
    )

    /**
     * Builds a project. Kotlin sources compile with the payload's own compiler
     * ([ForgeCompiler]); Java sources keep the original javac path. The app's
     * package and label come from [appIdentity], so app two cannot replace app
     * one; when it is null they are derived from the project folder.
     */
    suspend fun build(
        project: File,
        outputName: String = "app",
        appIdentity: host.vorv.appbuild.AppIdentity.Identity? = null,
    ): Build = withContext(Dispatchers.IO) {
        val steps = mutableListOf<String>()
        fun fail(step: String, detail: String, file: String? = null): Build {
            steps += "FAIL $step: $detail"
            return Build(false, null, steps, detail, failureFile = file)
        }

        // A build that fails must not leave the previous APK in the project.
        // native_test installs whatever APK it is pointed at, so a stale one
        // passes every check and the new app is reported as working without
        // ever having been built. Clearing it first is the only ordering that
        // makes a failure visible.
        val deliverable = deliverableApk(project, outputName)
        val hadPrevious = deliverable.isFile
        clearPreviousApk(deliverable)?.let { return@withContext fail("clean", it) }
        steps += if (hadPrevious) "clean: removed the previous ${deliverable.name}"
        else "clean: no previous APK in the project"

        runtime.provision().onFailure { return@withContext fail("runtime", it.message ?: it.javaClass.simpleName) }

        // A-46: provision() proves the payload exists, not that it is still
        // the payload this APK shipped. The files executed below live in
        // filesDir and are writable, so their bytes must match the inventory.
        val toolchainProblems = runtime.verifyToolchain(
            listOf(
                runtime.androidJar,
                runtime.d8Jar,
                runtime.apksignerJar,
                jvmModules(runtime.home) ?: File(runtime.home, "lib/modules"),
            ),
        )
        if (toolchainProblems.isNotEmpty()) {
            return@withContext fail("toolchain", toolchainProblems.joinToString("; "))
        }
        steps += "toolchain: 4 executable payload file(s) match the pinned sha256"

        val allSources = project.walkTopDown()
            .filter { it.isFile && (it.extension == "java" || it.extension == "kt") }
            .toList()
        if (allSources.isEmpty()) return@withContext fail("sources", "no .kt or .java files in ${project.name}")
        val kotlinSources = allSources.filter { it.extension == "kt" }
        val javaSources = allSources.filter { it.extension == "java" }
        if (kotlinSources.isNotEmpty() && javaSources.isNotEmpty()) {
            return@withContext fail("sources", "this project mixes .kt and .java; one language per project")
        }

        // The app writes its own text manifest, and the compiler turns it into
        // Android's binary form along with every layout, drawable, icon and
        // values entry. There is no template any more: what the model and the
        // scaffold wrote IS the app.
        val identity = appIdentity ?: host.vorv.appbuild.AppIdentity.derive(project.name)
        val manifestFile = File(project, "AndroidManifest.xml")
        if (!manifestFile.isFile) return@withContext fail("manifest", "the app has no AndroidManifest.xml")
        val manifestText = try {
            manifestFile.readText()
        } catch (e: Exception) {
            return@withContext fail("manifest", "could not read AndroidManifest.xml: ${e.message}")
        }
        val compiledResources = try {
            host.vorv.forge.res.ResCompiler(identity.packageName, identity.label)
                .compile(File(project, "res"), manifestText)
        } catch (e: host.vorv.forge.res.ResCompiler.ResException) {
            return@withContext fail("resources", e.message ?: "the resources did not compile", e.file)
        }
        steps += "resources: ${compiledResources.resFiles.size} file(s), ${compiledResources.ids.size} resource id(s)"
        steps += "identity: ${identity.packageName} (${identity.label})"

        val work = File(project.parentFile, "${project.name}-build").apply { deleteRecursively(); mkdirs() }
        val classes = File(work, "classes").apply { mkdirs() }
        val dex = File(work, "dex").apply { mkdirs() }

        val gen = File(work, "gen").apply { mkdirs() }
        val kotlinProject = kotlinSources.isNotEmpty()
        val rClassFile = if (kotlinProject) {
            File(gen, "R.kt").apply { writeText(compiledResources.rClass) }
        } else {
            File(gen, "R.java").apply { writeText(compiledResources.rClassJava) }
        }

        val dexFile: File
        if (!kotlinProject) {
            val entry = javaSources.firstOrNull { it.name == "Main.java" }
                ?: return@withContext fail("sources", "no Main.java: a built app starts at host.vorv.app.Main")
            val javac = runtime.exec(
                runtime.tool(
                    "javac",
                    "-source", "8", "-target", "8",
                    "-bootclasspath", runtime.androidJar.absolutePath,
                    "-classpath", runtime.androidJar.absolutePath,
                    "-encoding", "UTF-8",
                    "-nowarn",
                    "-d", classes.absolutePath,
                    *javaSources.map { it.absolutePath }.toTypedArray(),
                    rClassFile.absolutePath,
                ),
            )
            if (!javac.ok) return@withContext fail("javac", javac.tail())
            entryPointProblem(classes)?.let { return@withContext fail("javac", it) }
            steps += "javac: ${javaSources.size} file(s) → ${javac.ms}ms"

            val classFiles = classes.walkTopDown().filter { it.extension == "class" }.toList()
            if (classFiles.isEmpty()) return@withContext fail("javac", "compiled nothing")
            val dexed = runtime.exec(
                runtime.tool(
                    "java",
                    "-cp", runtime.d8Jar.absolutePath,
                    "com.android.tools.r8.D8",
                    "--lib", runtime.androidJar.absolutePath,
                    "--min-api", "24",
                    "--release",
                    "--output", dex.absolutePath,
                    *classFiles.map { it.absolutePath }.toTypedArray(),
                ),
            )
            if (!dexed.ok) return@withContext fail("d8", dexed.tail())
            dexFile = File(dex, "classes.dex")
            if (!dexFile.isFile) return@withContext fail("d8", "no classes.dex produced")
            steps += "d8: ${classFiles.size} class(es) → classes.dex ${dexFile.length()}b"
        } else {
            // Kotlin: the payload's own compiler, then d8 — both already carried
            // in this APK. The Debian guest has no android.jar and no dexer, so
            // it is deliberately not used here.
            val compiler = ForgeCompiler(
                javaCommand = runtime.tool("java"),
                toolchainLibDir = runtime.toolsDir,
                androidJar = runtime.androidJar,
                workRoot = work,
                toolchainVerifier = { files -> runtime.verifyToolchain(files) },
            )
            val compiled = compiler.compileAndDex(
                runId = "app",
                sources = kotlinSources + rClassFile,
                targetClasspath = listOf(runtime.androidJar),
                minApi = 24,
                runtimeJarsInDex = listOf(File(runtime.toolsDir, ForgeJars.KOTLIN_STDLIB)),
            )
            when (compiled) {
                is ForgeCompiler.Result.Failed ->
                    return@withContext fail(compiled.stage.name.lowercase(), compiled.detail)
                is ForgeCompiler.Result.Ok -> {
                    dexFile = compiled.dex
                    entryPointProblem(File(work, "app/classes"))?.let { return@withContext fail("kotlin", it) }
                    steps += "kotlin: ${kotlinSources.size} file(s) → ${compiled.classCount} class(es) " +
                        "in ${compiled.elapsedMs}ms"
                    steps += "d8: classes.dex ${dexFile.length()}b"
                }
            }
        }

        // The manifest declares screens; the compiler must have produced every
        // one of them. A missing class is an install that crashes on tap.
        val classesRoot = if (kotlinProject) File(work, "app/classes") else classes
        for (activity in compiledResources.activities) {
            val classFile = File(classesRoot, activity.replace('.', '/') + ".class")
            if (!classFile.isFile) {
                return@withContext fail(
                    "manifest",
                    "the manifest declares $activity but no such class compiled",
                    "AndroidManifest.xml",
                )
            }
        }
        steps += "manifest: ${compiledResources.activities.size} activit(ies) have a class"

        val unsigned = File(work, "$outputName-unsigned.apk")
        try {
            packApk(
                manifest = compiledResources.manifest,
                resources = compiledResources.resFiles,
                arsc = compiledResources.arsc,
                dex = dexFile,
                out = unsigned,
            )
        } catch (e: Exception) {
            return@withContext fail("package", e.message ?: "could not write the apk")
        }
        steps += "package: ${unsigned.length()}b"

        val keystore = ensureKeystore() ?: return@withContext fail("sign", "could not create the signing key")
        val signed = File(work, "$outputName.apk")
        val sign = runtime.exec(
            runtime.tool(
                "java",
                "-jar", runtime.apksignerJar.absolutePath,
                "sign",
                "--ks", keystore.file.absolutePath,
                "--ks-pass", "pass:${keystore.password}",
                "--key-pass", "pass:${keystore.password}",
                "--ks-key-alias", KEY_ALIAS,
                "--out", signed.absolutePath,
                unsigned.absolutePath,
            ),
        )
        if (!sign.ok) return@withContext fail("sign", sign.tail())
        steps += "sign: ${signed.length()}b"

        // A signature that was not checked is a guess: ask apksigner itself.
        val verify = runtime.exec(
            runtime.tool(
                "java",
                "-jar", runtime.apksignerJar.absolutePath,
                "verify", "--print-certs", signed.absolutePath,
            ),
        )
        if (!verify.ok) return@withContext fail("verify", verify.tail())
        val signer = verify.output.lineSequence().firstOrNull { it.contains("certificate DN") }?.trim()
            ?: return@withContext fail("verify", "signature verified but no signer was reported")
        steps += "verify: $signer"

        // NativeTestTool refuses an APK that is not inside the project folder,
        // and the work dir is a sibling of it. The deliverable therefore lands
        // in the project; the work dir keeps the intermediate artifacts.
        deliverApk(signed, deliverable)?.let { return@withContext fail("deliver", it) }
        val bytes = deliverable.length()
        val digest = sha256(deliverable)
        steps += "deliver: ${deliverable.absolutePath} ($bytes bytes, sha256 ${digest.take(16)}…)"

        Build(true, deliverable, steps, null, identity.packageName, identity.label, digest, bytes)
    }

    /**
     * One signing key per app install, created on first build and kept in
     * private storage. Android identifies an app by this key, so it must never
     * be regenerated under a name already in use — an update signed with a new
     * key is rejected, which is the correct, visible failure.
     */
    private suspend fun ensureKeystore(): SigningKey? = ensureSigningKey(signingDir) { dest, password ->
        runtime.exec(
            runtime.tool(
                "keytool",
                "-genkeypair",
                "-keystore", dest.absolutePath,
                "-storepass", password,
                "-keypass", password,
                "-alias", KEY_ALIAS,
                "-keyalg", "RSA",
                "-keysize", "2048",
                "-validity", "10000",
                "-dname", "CN=Vorv",
            ),
            timeoutMs = 120_000,
        )
    }

    private companion object {
        const val KEY_ALIAS = "vorv"
    }
}

/**
 * Where the finished APK must land: inside the project folder.
 *
 * [host.vorv.tools.NativeTestTool] canonicalises the path it is given and
 * refuses anything that is not under the project root, so an APK written to
 * the build directory beside the project could never be installed or tested.
 */
internal fun deliverableApk(project: File, outputName: String): File =
    File(project, "$outputName.apk")

/**
 * Deletes the APK a previous build delivered, before this build does anything
 * else. Returns null when there is nothing left to test by mistake, or the
 * reason the build must not continue.
 */
internal fun clearPreviousApk(deliverable: File): String? {
    if (!deliverable.exists()) return null
    if (deliverable.delete()) return null
    return "could not remove the previous ${deliverable.name}; a stale APK would pass the test " +
        "in place of this build"
}

/**
 * #233: the template manifest's only activity is `host.vorv.app.Main`, but the
 * builder never looked at what javac actually produced. A project whose
 * Main.java declares another package compiled, signed, verified and installed,
 * then died with ClassNotFoundException on launch. The compiled entry point is
 * the fact to check, not the source file's name.
 */
internal fun entryPointProblem(classes: File): String? {
    if (File(classes, "host/vorv/app/Main.class").isFile) return null
    return "Main did not compile to host.vorv.app.Main: the APK's launcher is " +
        "host.vorv.app.Main, so Main.kt (or Main.java) must declare 'package host.vorv.app' and " +
        "a Main class that extends Activity"
}

/**
 * #232: repacking must preserve the template's compression. A fresh
 * `ZipEntry(name)` defaults to DEFLATED, which silently compressed
 * `resources.arsc`; Android 11+ refuses to install an APK whose resources.arsc
 * is compressed or not 4-byte aligned (install failure -124), while apksigner
 * still verifies the signature and build_app reported success. Stored entries
 * keep their CRC and sizes and get Android's 0xD935 padding extra field so
 * their data begins on a 4-byte boundary. The result is parsed back by
 * [packagingProblems] before it may be signed.
 */
/**
 * Writes the APK from the compiled pieces: the binary manifest, the resource
 * table, every compiled `res/` file and the dex.
 *
 * `resources.arsc` is the one entry Android is strict about: it must be stored
 * (not deflated) and 4-byte aligned, or an Android 11+ device refuses the
 * install with -124 while the signature still verifies. [packagingProblems]
 * reads the finished bytes back and refuses to return an unusable APK.
 */
internal fun packApk(
    manifest: ByteArray,
    resources: Map<String, ByteArray>,
    arsc: ByteArray,
    dex: File,
    out: File,
) {
    val entries = mutableListOf<Pair<String, ByteArray>>()
    entries += "AndroidManifest.xml" to manifest
    entries += "resources.arsc" to arsc
    for ((path, bytes) in resources) entries += path to bytes
    entries.sortBy { it.first }

    val overhead = zipExtraOverhead()
    BufferedOutputStream(FileOutputStream(out)).use { file ->
        val counting = CountingOutputStream(file)
        ZipOutputStream(counting).use { writer ->
            for ((name, bytes) in entries) {
                val entry = ZipEntry(name).apply { time = 315532800000L }
                if (name == "resources.arsc") {
                    entry.method = ZipEntry.STORED
                    entry.size = bytes.size.toLong()
                    entry.compressedSize = bytes.size.toLong()
                    entry.crc = crc32(bytes)
                    entry.extra = alignmentExtra(counting.count, name, 4, overhead)
                } else {
                    entry.method = ZipEntry.DEFLATED
                }
                writer.putNextEntry(entry)
                writer.write(bytes)
                writer.closeEntry()
            }
            val dexEntry = ZipEntry("classes.dex").apply {
                size = dex.length()
                time = 315532800000L
            }
            writer.putNextEntry(dexEntry)
            dex.inputStream().use { it.copyTo(writer) }
            writer.closeEntry()
        }
    }
    packagingProblems(out).takeIf { it.isNotEmpty() }?.let { problems ->
        throw IllegalStateException("the packaged APK is not installable: ${problems.joinToString("; ")}")
    }
}

private fun crc32(bytes: ByteArray): Long {
    val crc = java.util.zip.CRC32()
    crc.update(bytes)
    return crc.value
}

internal fun packApkFrom(template: File, dex: File, out: File, manifest: ByteArray? = null) {
    val overhead = zipExtraOverhead()
    BufferedOutputStream(FileOutputStream(out)).use { file ->
        val counting = CountingOutputStream(file)
        ZipOutputStream(counting).use { writer ->
            ZipFile(template).use { zip ->
                zip.entries().asSequence().forEach { entry ->
                    if (entry.name == "classes.dex") return@forEach
                    if (manifest != null && entry.name == "AndroidManifest.xml") {
                        // The one entry this build rewrites: same position, new
                        // bytes. The id and label are in its string pool.
                        val replacement = ZipEntry("AndroidManifest.xml").apply {
                            method = ZipEntry.DEFLATED
                            time = entry.time
                        }
                        writer.putNextEntry(replacement)
                        writer.write(manifest)
                        writer.closeEntry()
                        return@forEach
                    }
                    writer.putNextEntry(copyEntry(entry, counting.count, overhead))
                    zip.getInputStream(entry).use { it.copyTo(writer) }
                    writer.closeEntry()
                }
            }
            val dexEntry = ZipEntry("classes.dex").apply {
                size = dex.length()
                time = 315532800000L // fixed stamp: identical source → identical apk
            }
            writer.putNextEntry(dexEntry)
            dex.inputStream().use { it.copyTo(writer) }
            writer.closeEntry()
        }
    }
    packagingProblems(out).takeIf { it.isNotEmpty() }?.let { problems ->
        throw IllegalStateException("the packaged APK is not installable: ${problems.joinToString("; ")}")
    }
}

private fun copyEntry(entry: ZipEntry, offset: Long, extraOverhead: Int): ZipEntry {
    val copy = ZipEntry(entry.name).apply {
        method = entry.method
        time = entry.time
        comment = entry.comment
    }
    if (entry.method == ZipEntry.STORED) {
        copy.size = entry.size
        copy.compressedSize = entry.size
        copy.crc = entry.crc
        copy.extra = alignmentExtra(offset, entry.name, 4, extraOverhead)
    }
    return copy
}

/**
 * Bytes the JDK's ZipOutputStream adds to every local header on its own.
 *
 * On the bundled JDK 17 it writes a 9-byte 0x5455 extended-timestamp field
 * whenever the entry has a time, on top of `entry.extra`. The alignment
 * padding was computed without those 9 bytes, so resources.arsc landed at
 * offset 537 on the phone (odd, not 4-byte aligned) and the installer would
 * refuse the APK. The host JVM did not add the field, so unit tests passed
 * while the phone build failed. Measuring the overhead with the same JVM and
 * the same entry time makes the padding right wherever the build runs.
 */
private fun zipExtraOverhead(): Int {
    val bytes = java.io.ByteArrayOutputStream()
    ZipOutputStream(bytes).use { z ->
        z.putNextEntry(
            ZipEntry("x").apply {
                time = 315532800000L
                method = ZipEntry.STORED
                size = 0
                compressedSize = 0
                crc = 0
            },
        )
        z.closeEntry()
    }
    val b = bytes.toByteArray()
    if (b.size < 30 || le32(b, 0) != 0x04034b50) return 0
    return le16(b, 28)
}

/**
 * The local file header is 30 bytes + name + extra and starts at [offset]. The
 * 0xD935 field is Android's alignment marker: u16 id, u16 data length, u16
 * alignment, then padding, so its total size is 6 + pad. [extraOverhead] is
 * what ZipOutputStream appends beside it (see [zipExtraOverhead]).
 */
private fun alignmentExtra(offset: Long, name: String, alignment: Int, extraOverhead: Int = 0): ByteArray {
    val nameLen = name.toByteArray(Charsets.UTF_8).size
    val minimum = offset + 30 + nameLen + extraOverhead + 6
    val pad = ((alignment - (minimum % alignment)) % alignment).toInt()
    val dataLen = 2 + pad
    val extra = ByteArray(4 + dataLen)
    extra[0] = 0x35
    extra[1] = 0xD9.toByte()
    extra[2] = dataLen.toByte()
    extra[3] = (dataLen shr 8).toByte()
    extra[4] = alignment.toByte()
    extra[5] = (alignment shr 8).toByte()
    return extra
}

/**
 * Reads the APK back and returns what Android would refuse at install. This is
 * a central-directory parse, not a restatement of the writer's bookkeeping:
 * the offset it checks is the one a package installer would use.
 */
internal fun packagingProblems(apk: File): List<String> {
    if (!apk.isFile) return listOf("missing: ${apk.name}")
    val problems = mutableListOf<String>()
    RandomAccessFile(apk, "r").use { raf ->
        val length = raf.length()
        if (length < 22) return listOf("not a zip archive (${length} bytes)")
        val tailLen = minOf(length, 0xFFFFL + 22).toInt()
        val tail = ByteArray(tailLen)
        raf.seek(length - tailLen)
        raf.readFully(tail)
        var eocd = -1
        for (i in tailLen - 22 downTo 0) {
            if (le32(tail, i) == 0x06054b50) {
                eocd = i
                break
            }
        }
        if (eocd < 0) return listOf("no end-of-central-directory record")
        val count = le16(tail, eocd + 10)
        val cdOffset = le32(tail, eocd + 16).toLong() and 0xFFFFFFFFL
        var entryOffset = cdOffset
        val header = ByteArray(46)
        for (i in 0 until count) {
            raf.seek(entryOffset)
            raf.readFully(header)
            if (le32(header, 0) != 0x02014b50) {
                problems += "bad central directory entry at $entryOffset"
                break
            }
            val method = le16(header, 10)
            val nameLen = le16(header, 28)
            val extraLen = le16(header, 30)
            val commentLen = le16(header, 32)
            val localOffset = le32(header, 42).toLong() and 0xFFFFFFFFL
            val nameBytes = ByteArray(nameLen)
            raf.seek(entryOffset + 46)
            raf.readFully(nameBytes)
            val name = String(nameBytes, Charsets.UTF_8)
            if (name == "resources.arsc" && method != ZipEntry.STORED) {
                problems += "resources.arsc is compressed (method $method); Android 11+ refuses to install it"
            }
            if (method == ZipEntry.STORED) {
                val local = ByteArray(30)
                raf.seek(localOffset)
                raf.readFully(local)
                if (le32(local, 0) != 0x04034b50) {
                    problems += "bad local header for $name"
                } else {
                    val dataOffset = localOffset + 30 + le16(local, 26) + le16(local, 28)
                    if (dataOffset % 4 != 0L) {
                        problems += "$name is stored but not 4-byte aligned (offset $dataOffset)"
                    }
                }
            }
            entryOffset += 46L + nameLen + extraLen + commentLen
        }
    }
    return problems
}

private fun le16(b: ByteArray, offset: Int): Int =
    (b[offset].toInt() and 0xff) or ((b[offset + 1].toInt() and 0xff) shl 8)

private fun le32(b: ByteArray, offset: Int): Int =
    (b[offset].toInt() and 0xff) or
        ((b[offset + 1].toInt() and 0xff) shl 8) or
        ((b[offset + 2].toInt() and 0xff) shl 16) or
        ((b[offset + 3].toInt() and 0xff) shl 24)

private class CountingOutputStream(private val sink: OutputStream) : OutputStream() {
    var count: Long = 0L
        private set

    override fun write(b: Int) {
        sink.write(b)
        count++
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        sink.write(b, off, len)
        count += len
    }

    override fun flush() = sink.flush()

    override fun close() = sink.close()
}

/** The signing identity for every app this install builds. */
internal data class SigningKey(val file: File, val password: String)

/**
 * #80: the password is written and synced BEFORE keytool creates the keystore,
 * and keytool writes a staging file that only becomes `phone.jks` after it
 * succeeded. The old order created the keystore first and the password second:
 * a kill in that gap left a key nobody knows, and every later build failed to
 * create one because the file already existed. No order can make a lost
 * password recoverable, but this one never creates that state.
 */
internal suspend fun ensureSigningKey(
    dir: File,
    keytool: suspend (keystore: File, password: String) -> ForgeRuntime.Exec,
): SigningKey? {
    dir.mkdirs()
    val file = File(dir, "phone.jks")
    val secret = File(dir, "phone.pass")
    if (file.isFile && secret.isFile) {
        val password = secret.readText().trim()
        if (password.isNotEmpty()) return SigningKey(file, password)
    }
    // A keystore with no usable password can never sign again. Remove it so a
    // fresh identity can be created instead of keytool failing forever on it.
    if (file.isFile && !file.delete()) return null
    val stage = File(dir, "phone.jks.new")
    stage.delete()
    val password = ByteArray(24).also { SecureRandom().nextBytes(it) }
        .joinToString("") { "%02x".format(it) }
    if (!writeAtomically(secret, password)) return null
    val made = keytool(stage, password)
    if (!made.ok || !stage.isFile) {
        stage.delete()
        return null
    }
    if (!moveIntoPlace(stage, file)) {
        stage.delete()
        return null
    }
    return SigningKey(file, password)
}

/**
 * #81: the signed APK used to be copied with `copyTo` straight onto the
 * deliverable path, so a kill mid-copy left a truncated APK inside the project
 * where native_test would try to install it. The copy is written beside it,
 * synced, and only then renamed over the old file; a failure leaves the
 * previous APK exactly as it was.
 */
internal fun deliverApk(
    signed: File,
    deliverable: File,
    copy: (File, File) -> Unit = ::copyWithSync,
): String? {
    val part = File(deliverable.parentFile ?: File("."), "${deliverable.name}.part")
    part.delete()
    return try {
        copy(signed, part)
        if (!moveIntoPlace(part, deliverable)) "could not move the built APK into ${deliverable.path}"
        else null
    } catch (e: Exception) {
        "could not write ${deliverable.name}: ${e.message ?: e.javaClass.simpleName}"
    } finally {
        part.delete()
    }
}

private fun copyWithSync(from: File, to: File) {
    from.inputStream().use { input ->
        FileOutputStream(to).use { out ->
            input.copyTo(out)
            out.fd.sync()
        }
    }
}

/** The digest the card shows, read from the finished bytes. */
internal fun sha256(file: File): String {
    val md = java.security.MessageDigest.getInstance("SHA-256")
    file.inputStream().buffered().use { input ->
        val buf = ByteArray(1 shl 16)
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            md.update(buf, 0, n)
        }
    }
    return md.digest().joinToString("") { "%02x".format(it) }
}

private fun writeAtomically(file: File, text: String): Boolean {
    file.parentFile?.mkdirs()
    val tmp = File(file.parentFile ?: File("."), "${file.name}.tmp")
    return try {
        FileOutputStream(tmp).use { out ->
            out.write(text.toByteArray(Charsets.UTF_8))
            out.fd.sync()
        }
        moveIntoPlace(tmp, file)
    } catch (e: IOException) {
        false
    } finally {
        tmp.delete()
    }
}

private fun moveIntoPlace(from: File, to: File): Boolean = try {
    Files.move(
        from.toPath(),
        to.toPath(),
        StandardCopyOption.REPLACE_EXISTING,
        StandardCopyOption.ATOMIC_MOVE,
    )
    true
} catch (e: AtomicMoveNotSupportedException) {
    try {
        Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
        true
    } catch (e: IOException) {
        false
    }
} catch (e: IOException) {
    false
}
