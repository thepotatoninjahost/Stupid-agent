package host.vorv.watchdog

import android.content.Context
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec

/**
 * H-6: the software patch key and the signed patches must not be restorable
 * onto another device. The key moves to noBackupFilesDir, and both backup
 * rule files exclude the patch directories.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class PatchKeyBackupTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `backup rules exclude the patch key and the patch artifacts`() {
        // A-212: a substring match cannot tell a real exclude from a comment,
        // and it did not check WHICH section an exclude sits in. Parse the
        // elements and assert each section on its own.
        for (name in listOf("backup_rules.xml", "data_extraction_rules.xml")) {
            val text = xml(name)
            val sections = if (name == "backup_rules.xml") {
                listOf("full-backup-content" to text)
            } else {
                listOf("cloud-backup" to section(text, "cloud-backup"),
                    "device-transfer" to section(text, "device-transfer"))
            }
            for ((label, body) in sections) {
                val excludes = excludes(body)
                for (path in listOf("hotpatch", "hotpatch_quarantine", "patchkeys")) {
                    assertTrue(
                        "$name/$label must exclude the file domain path \"$path\", got $excludes",
                        ("file" to path) in excludes,
                    )
                }
            }
        }
    }

    @Test
    fun `the legacy key moves out of filesDir and still parses`() {
        val oldDir = File(context.filesDir, "patchkeys").apply { mkdirs() }
        val pair = newKeyPair()
        File(oldDir, "patch.key").writeBytes(pair.first)
        File(oldDir, "patch.pub").writeBytes(pair.second)

        val newDir = File(context.noBackupFilesDir, "patchkeys").apply { mkdirs() }
        PatchKeys.migrateLegacyFallback(context, newDir)

        assertTrue(File(newDir, "patch.key").exists())
        assertTrue(File(newDir, "patch.pub").exists())
        assertFalse("the backed-up copy must be gone", File(oldDir, "patch.key").exists())
        assertFalse("the backed-up copy must be gone", File(oldDir, "patch.pub").exists())

        val kf = KeyFactory.getInstance(algorithm())
        kf.generatePrivate(PKCS8EncodedKeySpec(File(newDir, "patch.key").readBytes()))
        kf.generatePublic(X509EncodedKeySpec(File(newDir, "patch.pub").readBytes()))
    }

    @Test
    fun `an unparseable legacy key is left where it was, not deleted`() {
        val oldDir = File(context.filesDir, "patchkeys").apply { mkdirs() }
        File(oldDir, "patch.key").writeBytes(byteArrayOf(1, 2, 3))
        File(oldDir, "patch.pub").writeBytes(byteArrayOf(4, 5, 6))

        val newDir = File(context.noBackupFilesDir, "patchkeys").apply { mkdirs() }
        PatchKeys.migrateLegacyFallback(context, newDir)

        assertTrue("a key that cannot be parsed is still the only key", File(oldDir, "patch.key").exists())
        assertFalse(File(newDir, "patch.key").exists())
    }

    private fun algorithm() = if (Build.VERSION.SDK_INT >= 33) "Ed25519" else "EC"

    private fun newKeyPair(): Pair<ByteArray, ByteArray> {
        val alg = algorithm()
        val gen = KeyPairGenerator.getInstance(alg)
        if (alg == "EC") gen.initialize(ECGenParameterSpec("secp256r1"))
        val kp = gen.generateKeyPair()
        return kp.private.encoded to kp.public.encoded
    }

    /** The body of one data-extraction section, without its sibling. */
    private fun section(text: String, tag: String): String {
        val start = text.indexOf("<$tag>")
        val end = text.indexOf("</$tag>", start)
        assertTrue("$tag section must exist", start >= 0 && end > start)
        return text.substring(start, end)
    }

    /** Every `<exclude domain="…" path="…" />` in [body], as pairs. */
    private fun excludes(body: String): Set<Pair<String, String>> =
        Regex("""<exclude\s+domain="([^"]+)"\s+path="([^"]+)"\s*/>""")
            .findAll(body)
            .map { it.groupValues[1] to it.groupValues[2] }
            .toSet()

    /** Gradle's test cwd is the module directory; accept either layout. */
    private fun xml(name: String): String {
        val candidates = listOf(
            File("src/main/res/xml/$name"),
            File("app/src/main/res/xml/$name"),
        )
        val file = candidates.firstOrNull { it.exists() }
            ?: error("no $name under ${candidates.joinToString { it.absolutePath }}")
        return file.readText()
    }
}
