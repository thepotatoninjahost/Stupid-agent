package host.vorv.linux

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * A-271 — the install creates `/usr/bin/javac` as a link whose target is an
 * absolute guest path. The host's `File.isFile` resolves that against
 * Android's root, not the guest's, so Setup showed the "Install the build
 * tools" label beside the install's own "ALL GOOD" sentence.
 */
class LinuxToolchainInstalledTest {

    private val work: File = Files.createTempDirectory("vorv-installed").toFile()

    @After
    fun tearDown() {
        work.deleteRecursively()
    }

    private fun file(relative: String): File =
        File(work, relative).apply {
            parentFile?.mkdirs()
            writeText("")
        }

    private fun link(relative: String, target: String) {
        val path = File(work, relative)
        path.parentFile?.mkdirs()
        Files.createSymbolicLink(path.toPath(), File(target).toPath())
    }

    @Test
    fun `an absolute guest link into the rootfs counts as installed`() {
        file("usr/lib/jvm/java-17-openjdk-arm64/bin/javac")
        link("usr/bin/javac", "/usr/lib/jvm/java-17-openjdk-arm64/bin/javac")
        file("usr/bin/aapt")
        assertTrue(LinuxToolchain.looksInstalled(work))
    }

    @Test
    fun `a relative link is resolved inside the guest`() {
        file("usr/lib/jvm/java-17-openjdk-arm64/bin/javac")
        link("usr/bin/javac", "../lib/jvm/java-17-openjdk-arm64/bin/javac")
        file("usr/bin/aapt")
        assertTrue(LinuxToolchain.looksInstalled(work))
    }

    @Test
    fun `a dangling link is not installed`() {
        link("usr/bin/javac", "/usr/lib/jvm/java-17-openjdk-arm64/bin/javac")
        file("usr/bin/aapt")
        assertFalse(LinuxToolchain.looksInstalled(work))
    }

    @Test
    fun `a link that escapes the guest tree is not installed`() {
        link("usr/bin/javac", "/../../../../etc/passwd")
        file("usr/bin/aapt")
        assertFalse(LinuxToolchain.looksInstalled(work))
    }

    @Test
    fun `a link loop is refused instead of followed forever`() {
        link("usr/bin/javac", "javac")
        file("usr/bin/aapt")
        assertFalse(LinuxToolchain.looksInstalled(work))
    }
}
