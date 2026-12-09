package host.vorv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.time.Instant

/**
 * Android accepts an in-place update only when the signing certificate is the
 * same and the versionCode is equal or higher
 * (https://developer.android.com/google/play/app-updates). A different
 * certificate forces an uninstall, and an uninstall deletes all app data.
 *
 * `app/vorv-debug.pin` records the sideload key's certificate and the exact
 * versionCode the build ships; `tools/forge/verify-apk-signing.py` checks the
 * built APK against the same file in CI. This test checks the source material,
 * so a replaced keystore or a stale version pin fails before a build runs.
 */
class UpdateKeyTest {

    private fun find(name: String): File =
        listOf(File(name), File("app/$name")).firstOrNull { it.isFile }
            ?: error("$name not found from ${File(".").absolutePath}")

    private fun pin(): Map<String, String> =
        find("vorv-debug.pin").readLines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .associate { line ->
                val key = line.substringBefore("=")
                key to line.substringAfter("=")
            }

    @Test
    fun `the committed debug keystore is the pinned update key`() {
        val pinned = pin().getValue("cert-sha256").replace(":", "").lowercase()
        val keyStore = KeyStore.getInstance(
            find("vorv-debug.keystore"),
            "android".toCharArray(),
        )
        val certificate = keyStore.getCertificate("vorvdebug") as X509Certificate
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(certificate.encoded)
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }

        assertEquals(
            "the debug keystore changed: an update over the installed app would " +
                "need an uninstall, which deletes app data",
            pinned,
            digest,
        )
        assertTrue(
            "the update key expires too soon for the phone to accept updates",
            certificate.notAfter.toInstant().isAfter(Instant.parse("2036-01-01T00:00:00Z")),
        )
    }

    @Test
    fun `the build versionCode matches the pinned versionCode exactly`() {
        val pinned = pin().getValue("version-code").toInt()
        assertEquals(
            "versionCode ${BuildConfig.VERSION_CODE} does not match the pinned " +
                "$pinned in app/vorv-debug.pin. The pin is exact so it cannot " +
                "go stale: set versionCode in app/build.gradle.kts and " +
                "version-code in the pin to the same number. A lower build is a " +
                "downgrade Android refuses; a higher one ships without the pin " +
                "moving.",
            pinned,
            BuildConfig.VERSION_CODE,
        )
    }
}
