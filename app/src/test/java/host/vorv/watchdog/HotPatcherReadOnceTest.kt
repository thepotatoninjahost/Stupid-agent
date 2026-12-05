package host.vorv.watchdog

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import java.io.File

/**
 * #127: the boot path read each patch dex TWICE — once to hash it and again
 * to verify its signature — doubling the boot-path memory for a full-size
 * patch and letting the two gates see different bytes if the file changed
 * between the reads.
 *
 * The claim pinned here is "the digest and the signature are checked against
 * ONE read of the dex". It is measured, not mocked: `/proc/self/io` `rchar`
 * is "the number of bytes returned by successful read(2) and similar system
 * calls ... unaffected by whether or not actual physical disk I/O was
 * required (the read might have been satisfied from pagecache)"
 * (proc_pid_io(5), https://man7.org/linux/man-pages/man5/proc_pid_io.5.html),
 * so a 1 MiB dex read twice shows ~2 MiB through the real boot path.
 *
 * PatchConsent's approval is hardware-bound — an AndroidKeyStore key that
 * refuses to sign without the user authenticating — so it is the one thing
 * doubled here; the hash and signature gates, both file reads, the quarantine
 * and the load log are the real code.
 */
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [34],
    application = android.app.Application::class,
    shadows = [HotPatcherReadOnceTest.ShadowPatchConsent::class],
)
class HotPatcherReadOnceTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @After
    fun resetRegistry() {
        PatchRegistry.resetForTest()
    }

    @Test
    fun `the digest and the signature are checked against one read of the dex`() {
        // The signing key files are written before the measured window, so the
        // only file read inside it is the patch dex itself.
        PatchKeys.resetForTest()
        assertTrue("a signing backend is required", PatchKeys.ensureKeys(context) != null)

        // Warm every class and code path the measured call uses: a first call
        // would otherwise load classes (and read their jars) inside the window.
        installPatch("warm_up", ByteArray(64 * 1024) { it.toByte() })
        HotPatcher.loadPendingPatches(context)
        clearPatchDir()

        val dexBytes = ByteArray(1 shl 20) { i -> (i * 31 + 7).toByte() }
        installPatch("read_once", dexBytes)

        val before = readChars()
        assumeTrue("/proc/self/io is not available on this host", before > 0)
        HotPatcher.loadPendingPatches(context)
        val after = readChars()
        assumeTrue("/proc/self/io is not available on this host", after > 0)

        val readForThisCall = after - before
        assertTrue(
            "the boot path read $readForThisCall bytes for a ${dexBytes.size}-byte dex; " +
                "it must read the dex once, not once per gate",
            readForThisCall < dexBytes.size * 3 / 2,
        )

        // Both gates really ran on that one read: the patch is refused at the
        // NEXT gate (no dispatchable class), not at the hash or the signature.
        val outcome = HotPatcher.loadLog(context).joinToString("\n")
        assertTrue(
            "expected the refusal past both byte gates, got: $outcome",
            outcome.contains("no dispatchable class"),
        )
        assertTrue(
            "the valid signature must not be reported as failed: $outcome",
            !outcome.contains("signature verification FAILED"),
        )
    }

    /**
     * A one-patch manifest, a real signature over the exact bytes, and the
     * consent id the boot gate reads. The class is deliberately outside the
     * dispatch surface: every gate up to (and including) the signature runs,
     * then the patch is quarantined before anything is loaded.
     */
    private fun installPatch(id: String, bytes: ByteArray) {
        val dir = File(context.filesDir, "hotpatch").apply { mkdirs() }
        File(dir, "$id.dex").writeBytes(bytes)
        val entry = JSONObject()
            .put("id", id)
            .put("sha256", HotPatcher.sha256Hex(bytes))
            .put("signature", PatchKeys.sign(context, bytes)!!)
            .put("classes", JSONArray().put("host.vorv.NotPatchable"))
            .put("minAppVersion", 0)
            .put("maxAppVersion", Int.MAX_VALUE)
        File(dir, "manifest.json").writeText(
            JSONObject().put("version", 2).put("patches", JSONArray().put(entry)).toString(),
        )
        HotPatcher.markPendingApply(context, id)
    }

    private fun clearPatchDir() {
        File(context.filesDir, "hotpatch").deleteRecursively()
        File(context.filesDir, "hotpatch_quarantine").deleteRecursively()
    }

    /** `rchar` from /proc/self/io, or -1 when the host has no procfs. */
    private fun readChars(): Long {
        val io = File("/proc/self/io")
        if (!io.isFile) return -1
        return io.readLines()
            .firstOrNull { it.startsWith("rchar:") }
            ?.substringAfter(':')?.trim()?.toLongOrNull() ?: -1
    }

    /**
     * The consent signature is produced by the phone's security hardware after
     * it authenticates the user; a JVM cannot do that. Everything else in the
     * boot path stays real.
     */
    @Implements(value = PatchConsent::class, isInAndroidSdk = false)
    class ShadowPatchConsent {
        @Implementation
        fun verify(context: Context, statement: String, token: String): Boolean = true
    }
}
