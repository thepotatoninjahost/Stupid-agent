package host.vorv.forge

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files

/**
 * #80: keytool used to create phone.jks before the generated password was
 * written to phone.pass. A kill between the two left a key nobody knows, and
 * every later build failed because keytool refuses to replace the file. These
 * cases pin the ordering (password durable first), the staging (keytool never
 * writes the live path), and that a failed attempt is retryable.
 */
class SigningKeyTest {

    private fun tempDir(): File =
        Files.createTempDirectory("vorv-signing").toFile().apply { deleteOnExit() }

    private fun ok() = ForgeRuntime.Exec(0, "", 0, timedOut = false)

    @Test
    fun `the password is durable before the keystore exists`() {
        val dir = tempDir()
        var passwordSeen = false
        var wroteStagingPath = false

        val key = runBlocking { ensureSigningKey(dir) { dest, password ->
            val secret = File(dir, "phone.pass")
            passwordSeen = secret.isFile && secret.readText() == password
            wroteStagingPath = dest.name == "phone.jks.new" && !File(dir, "phone.jks").exists()
            dest.writeBytes(byteArrayOf(1, 2, 3))
            ok()
        } }

        assertNotNull("a successful keytool must yield a key", key)
        assertTrue("phone.pass must exist before keytool starts", passwordSeen)
        assertTrue("keytool must write the staging file, not the live one", wroteStagingPath)
        assertEquals(File(dir, "phone.jks"), key!!.file)
        assertTrue(key.file.isFile)
    }

    @Test
    fun `a failed keytool leaves no keystore and the next attempt succeeds`() {
        val dir = tempDir()

        val first = runBlocking { ensureSigningKey(dir) { dest, _ ->
            dest.writeBytes(byteArrayOf(9))
            ForgeRuntime.Exec(1, "keytool failed", 0, timedOut = false)
        } }
        assertNull(first)
        assertFalse("a failed attempt must not create the signing identity", File(dir, "phone.jks").exists())
        assertFalse("a failed attempt must not leave the staging file", File(dir, "phone.jks.new").exists())

        var ran = false
        val second = runBlocking { ensureSigningKey(dir) { dest, _ ->
            ran = true
            dest.writeBytes(byteArrayOf(4))
            ok()
        } }
        assertTrue(ran)
        assertNotNull(second)
        assertTrue(File(dir, "phone.jks").isFile)
    }

    @Test
    fun `an existing key and password are reused without keytool`() {
        val dir = tempDir()
        File(dir, "phone.jks").writeBytes(byteArrayOf(1))
        File(dir, "phone.pass").writeText("secret")

        val key = runBlocking { ensureSigningKey(dir) { _, _ -> throw AssertionError("keytool must not run") } }

        assertEquals("secret", key!!.password)
        assertEquals(File(dir, "phone.jks"), key.file)
    }

    @Test
    fun `a keystore whose password was lost is replaced`() {
        val dir = tempDir()
        File(dir, "phone.jks").writeBytes(byteArrayOf(9, 9))

        val key = runBlocking { ensureSigningKey(dir) { dest, _ ->
            dest.writeBytes(byteArrayOf(7))
            ok()
        } }

        assertArrayEquals(byteArrayOf(7), File(dir, "phone.jks").readBytes())
        assertEquals("a fresh 24-byte password is 48 hex characters", 48, key!!.password.length)
    }
}
