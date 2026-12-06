package host.vorv.tools

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * #145: build_app reported ok=true (with a warning line) for an APK that
 * landed outside the computer's tree, while native_test refuses exactly that
 * path. The two tools must agree: a build native_test cannot install is not a
 * usable build.
 *
 * Proof note (#82/#85 precedent): the old decision only became observable
 * after a successful PhoneBuilder build, which needs the forge toolchain on
 * the phone; a JVM unit test cannot produce that signed APK, so this pins the
 * extracted rule directly. It is a documented exception, not a behavioural
 * old-code proof.
 */
class BuildAppOutputTest {

    @Test
    fun `an apk inside the computer tree is usable`() {
        val root = Files.createTempDirectory("computer").toFile()
        assertNull(outsideComputerRefusal(File(root, "todo/app.apk"), root))
    }

    @Test
    fun `an apk outside the computer tree is refused as unusable`() {
        val root = Files.createTempDirectory("computer").toFile()
        val outside = Files.createTempDirectory("elsewhere").toFile()
        val refusal = outsideComputerRefusal(File(outside, "app.apk"), root)
        assertNotNull(refusal)
        assertTrue("must name the reason: $refusal", refusal!!.contains("native_test"))
        assertTrue("must say the build is not usable: $refusal", refusal.contains("not usable"))
    }

    @Test
    fun `a sibling path with the same prefix is outside`() {
        val root = Files.createTempDirectory("computer").toFile()
        // /tmp/computer-xyz is NOT inside /tmp/computer even though the string
        // starts with the root's path.
        val sibling = File(root.parentFile, root.name + "-extra")
        assertNotNull(outsideComputerRefusal(File(sibling, "app.apk"), root))
    }
}
