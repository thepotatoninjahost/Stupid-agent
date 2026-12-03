package host.vorv.linux

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** Everything the Setup card says about the guest, read in one place. */
data class LinuxBootStatus(
    val available: Boolean,
    val payloadInApk: Boolean,
    val provisioned: Boolean,
    val diagnostics: String,
    val toolchainInstalled: Boolean,
)

/**
 * Reads every fact Setup shows, on a worker thread.
 *
 * `inspectPayload()` opens the APK as a zip, `diagnose()` reads the package
 * manager, lists `nativeLibraryDir` and lists the APK's assets, and
 * `looksInstalled()` stats the rootfs — all file I/O. It used to run inside
 * the ViewModel constructor, on the main thread, before the first frame
 * (#172).
 *
 * [looksInstalled] is injectable so a test can see which thread the read runs
 * on; production passes [LinuxToolchain.looksInstalled].
 */
suspend fun readLinuxBootStatus(
    guest: LinuxSystem,
    looksInstalled: (File) -> Boolean = LinuxToolchain::looksInstalled,
): LinuxBootStatus = withContext(Dispatchers.IO) {
    LinuxBootStatus(
        available = guest.isAvailable(),
        payloadInApk = guest.inspectPayload().payloadInApk,
        provisioned = guest.isProvisioned(),
        diagnostics = guest.diagnose(),
        toolchainInstalled = looksInstalled(guest.rootfs),
    )
}
