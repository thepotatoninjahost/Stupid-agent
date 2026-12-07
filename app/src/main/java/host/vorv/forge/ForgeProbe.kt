package host.vorv.forge

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Readiness for the app's own computer — the replacement for the Termux gates
 * (`TermuxProbe.termuxInstalled`, `runCommandGranted`, `readinessError`).
 *
 * Nothing here asks the user to install anything: the only inputs are the
 * files this APK shipped and the runtime it can execute.
 *
 * Every gate is `suspend` because the inventory gate hashes the provisioned
 * payload (~250 MB on a cold check) and the others stat the APK's files: none
 * of it may run on the thread drawing frames (#75).
 */
object ForgeProbe {

    data class Gate(val name: String, val ok: Boolean, val detail: String)

    /**
     * Mode A executes a private runtime from `nativeLibraryDir` (the only
     * location modern Android permits execve from for a bundled interpreter).
     */
    fun runtimeExecutable(context: Context): File =
        File(context.applicationInfo.nativeLibraryDir, "libforge-java.so")

    suspend fun gates(context: Context, paths: ForgePaths = ForgePaths(context)): List<Gate> {
        val runtime = runtimeExecutable(context)
        // The compiler, dexer and API jar are APK assets until the payload
        // is provisioned into filesDir/forge/tools (ForgeRuntime.provision).
        val libDir = ForgeRuntime(context).toolsDir
        val libs = listOf(
            "kotlin-compiler-embeddable-2.4.21.jar",
            "kotlin-stdlib-2.4.21.jar",
            "kotlinx-coroutines-core-jvm-1.11.0.jar",
            "annotations-26.0.2.jar",
            "d8.jar",
            "android.jar",
            "apksigner.jar",
        )
        val missingLibs = libs.filterNot { File(libDir, it).isFile }
        return listOf(
            Gate(
                name = "Runtime",
                ok = runtime.isFile && runtime.canExecute(),
                // A-45: the detail must come from the same canExecute() test as
                // ok. A present-but-not-executable launcher used to report
                // "Runtime — ready" while ok was false.
                detail = when {
                    !runtime.isFile -> "runtime missing from the APK"
                    !runtime.canExecute() ->
                        "runtime is present but not executable — reinstall the APK so Android extracts it with exec permission"
                    else -> "ready"
                },
            ),
            Gate(
                name = "Toolchain",
                ok = missingLibs.isEmpty(),
                detail = if (missingLibs.isEmpty()) "ready" else "missing: ${missingLibs.joinToString(", ")}",
            ),
            inventory(context, paths),
            Gate(
                name = "Workspace",
                ok = paths.root.isDirectory,
                detail = if (paths.root.isDirectory) "private compute root ready" else "not extracted yet",
            ),
        )
    }

    /**
     * The shipped inventory compared with the files actually provisioned.
     *
     * Until 2026-11 this gate only asked whether a manifest file existed, and
     * nothing ever wrote one, so it could never pass and no hash was ever
     * checked. The manifest is now generated at build time and verified here.
     * The result is cached per provisioned payload: hashing ~250 MB on every
     * readiness call would be a stall, and the `payload` stamp changes exactly
     * when the provisioned tree does. The mutex makes a cold check
     * single-flight, so two callers cannot hash the same payload twice.
     */
    @Volatile private var inventoryCache: Pair<String, Gate>? = null
    private val inventoryLock = Mutex()

    /**
     * #76: `lastModified()` is 0 both for a missing payload and for one that
     * exists but cannot be read, so two different states shared one cache
     * entry. The stamp names the state instead of collapsing it to a number.
     */
    internal fun payloadStamp(payload: File): String = when {
        payload.isFile && payload.canRead() -> "file:${payload.lastModified()}:${payload.length()}"
        payload.exists() -> "unreadable:${payload.isDirectory}"
        else -> "missing"
    }

    private suspend fun inventory(context: Context, paths: ForgePaths): Gate = inventoryLock.withLock {
        val stamp = payloadStamp(File(paths.root, "payload"))
        inventoryCache?.let { (at, gate) -> if (at == stamp) return@withLock gate }
        val text = try {
            withContext(Dispatchers.IO) {
                context.assets.open("forge/toolchain.manifest").bufferedReader().use { it.readText() }
            }
        } catch (e: java.io.IOException) {
            return@withLock Gate("Inventory", false, "this build ships no toolchain.manifest — nothing can vouch for the payload")
        }
        val gate = inventoryGate(text, paths.root)
        inventoryCache = stamp to gate
        gate
    }

    /**
     * Parses and verifies one inventory **on a worker thread**: this is where
     * the ~250 MB of SHA-256 I/O happens, and a cold readiness query must not
     * pay for it on the caller's thread (#75).
     *
     * [digest] is injectable so a test can see which thread the hashing runs
     * on; production passes [ToolchainManifest.sha256].
     */
    internal suspend fun inventoryGate(
        manifestText: String,
        root: File,
        digest: (File) -> String = ToolchainManifest::sha256,
    ): Gate = withContext(Dispatchers.IO) {
        val parsed = ToolchainManifest.parse(manifestText)
        if (parsed is ToolchainManifest.Parsed.Invalid) {
            return@withContext Gate("Inventory", false, "toolchain.manifest is invalid: ${parsed.reason}")
        }
        val entries = (parsed as ToolchainManifest.Parsed.Ok).entries
        val problems = ToolchainManifest.verify(entries, root, digest)
        if (problems.isEmpty()) {
            Gate("Inventory", true, "${entries.size} payload file(s) match their sha256")
        } else {
            val shown = problems.take(3).joinToString("; ")
            val rest = if (problems.size > 3) " (+${problems.size - 3} more)" else ""
            Gate("Inventory", false, shown + rest)
        }
    }

    /** One line for the model/tool layer: null when the forge is usable. */
    suspend fun readinessError(context: Context): String? {
        val bad = gates(context).filterNot { it.ok }
        if (bad.isEmpty()) return null
        return "Forge not ready: " + bad.joinToString("; ") { "${it.name} — ${it.detail}" }
    }
}
