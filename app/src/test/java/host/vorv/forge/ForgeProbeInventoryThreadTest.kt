package host.vorv.forge

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * #75: the first readiness check used to SHA-256 the whole provisioned payload
 * (~250 MB) on the caller's thread.
 *
 * The claim this test exercises is the thread the hashing runs on, not the
 * hash itself — [ToolchainManifestTest] already pins the digest logic.
 */
class ForgeProbeInventoryThreadTest {

    @Test
    fun `the inventory hash runs on a worker thread`() = runBlocking {
        val root = File(System.getProperty("java.io.tmpdir"), "forge-inventory-${System.nanoTime()}")
        assertTrue(root.mkdirs())
        val payload = File(root, "android.jar")
        payload.writeBytes("payload".toByteArray())
        val manifest = "android.jar ${ToolchainManifest.sha256(payload)} ${payload.length()}"

        val caller = Thread.currentThread()
        var worker: Thread? = null
        val gate = ForgeProbe.inventoryGate(manifest, root) { file ->
            worker = Thread.currentThread()
            ToolchainManifest.sha256(file)
        }

        assertTrue("a matching inventory passes: ${gate.detail}", gate.ok)
        assertNotNull("the injected digest must actually run", worker)
        assertNotSame("the hash must not run on the caller's thread", caller, worker)

        // The same gate is still a real check, not only a thread hop.
        val bad = ForgeProbe.inventoryGate(manifest, root) { "0".repeat(64) }
        assertFalse(bad.ok)
    }
}
