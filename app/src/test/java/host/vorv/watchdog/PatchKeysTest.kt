package host.vorv.watchdog

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec

/**
 * A-96: the AndroidKeyStore provider has no `Ed25519` KeyPairGenerator before
 * Android 15, so a new Keystore key must be EC on API 31-34; and a software
 * key written under an older OS must be read with its OWN algorithm after an
 * upgrade, or the device's patch identity changes and old patches stop
 * verifying.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class PatchKeysTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val softwareDir: File get() = File(context.noBackupFilesDir, "patchkeys")

    @Before
    fun clearKeyState() {
        PatchKeys.resetForTest()
        softwareDir.deleteRecursively()
        File(context.filesDir, "patchkeys").deleteRecursively()
    }

    @After
    fun forgetKeyState() {
        PatchKeys.resetForTest()
    }

    @Test
    fun `an existing software EC key keeps its algorithm on an OS that prefers Ed25519`() {
        // Written on API 31/32, where the software backend is EC. The OS now
        // reports 34, where a fresh key would be Ed25519 — but the identity
        // that may have signed installed patches is the EC one.
        writeSoftwarePair("EC")

        assertEquals("EC", PatchKeys.ensureKeys(context))
        val data = "a patch".toByteArray()
        val signature = PatchKeys.sign(context, data)
        assertNotNull("the existing EC key must still sign", signature)
        assertTrue("the signature must carry the key's own algorithm", signature!!.startsWith("EC:"))
        assertTrue(PatchKeys.verify(context, data, signature))
    }

    @Test
    fun `the Ed25519 keystore generator is only requested from Android 15`() {
        assertEquals("EC", PatchKeys.keystoreAlgorithmFor(null, 33))
        assertEquals("EC", PatchKeys.keystoreAlgorithmFor(null, 34))
        assertEquals("Ed25519", PatchKeys.keystoreAlgorithmFor(null, 35))
    }

    @Test
    fun `a new keystore signing key names its digests`() {
        // setDigests is required for EC signing keys; Ed25519 is pure EdDSA
        // and CTS generates it with DIGEST_NONE.
        assertEquals(listOf("SHA-256"), PatchKeys.keystoreDigestsFor("EC"))
        assertEquals(listOf("NONE"), PatchKeys.keystoreDigestsFor("Ed25519"))
    }

    @Test
    fun `an existing keystore key keeps its own algorithm across an OS upgrade`() {
        // A-93: an EC key made on Android 12 must not be used with Ed25519
        // after the upgrade just because the new OS supports Ed25519.
        assertEquals("EC", PatchKeys.keystoreAlgorithmFor("EC", 35))
        // Conscrypt reports Ed25519 by OID; both forms mean Ed25519.
        assertEquals("Ed25519", PatchKeys.keystoreAlgorithmFor("1.3.101.112", 35))
        assertEquals("Ed25519", PatchKeys.keystoreAlgorithmFor("Ed25519", 34))
        // An alias holding anything else is refused, not mis-signed.
        assertNull(PatchKeys.keystoreAlgorithmFor("RSA", 35))
    }

    @Test
    fun `an unreadable software keypair is removed before a fresh one is generated`() {
        softwareDir.mkdirs()
        File(softwareDir, "patch.key").writeBytes(byteArrayOf(1, 2, 3))
        File(softwareDir, "patch.pub").writeBytes(byteArrayOf(4, 5, 6))

        assertNull(PatchKeys.loadExistingSoftwareKeys(context))
        assertFalse(
            "a key that cannot parse must not stay and shadow a working backend",
            File(softwareDir, "patch.key").exists(),
        )
        assertFalse(File(softwareDir, "patch.pub").exists())

        val alg = PatchKeys.createSoftwareKeys(context)
        assertNotNull(alg)
        val pair = PatchKeys.parseSoftwareKeyPair(
            File(softwareDir, "patch.key").readBytes(),
            File(softwareDir, "patch.pub").readBytes(),
        )
        assertNotNull(pair)
        assertEquals(alg, pair!!.first)

        val data = "a patch".toByteArray()
        val signature = PatchKeys.sign(context, data)
        assertNotNull("the regenerated pair must be a working identity", signature)
        assertTrue(PatchKeys.verify(context, data, signature!!))
    }

    private fun writeSoftwarePair(alg: String) {
        val kpg = KeyPairGenerator.getInstance(alg)
        if (alg == "EC") kpg.initialize(ECGenParameterSpec("secp256r1"))
        val kp = kpg.generateKeyPair()
        softwareDir.mkdirs()
        File(softwareDir, "patch.key").writeBytes(kp.private.encoded)
        File(softwareDir, "patch.pub").writeBytes(kp.public.encoded)
    }
}
