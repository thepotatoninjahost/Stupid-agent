package host.vorv.forge

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Order 9: a real compile error on the phone must show its file and line.
 * kotlinc asked Jansi for colour diagnostics, the phone JVM failed to load
 * libjansi.so, and the build repair saw only an UnsatisfiedLinkError. Turning
 * Kotlin colours off keeps the real compiler error in plain text.
 */
class ForgeNoColorTest {

    @Test
    fun `the compiler JVM turns Kotlin colour output off and lets Jansi degrade`() {
        assertTrue(
            "kotlinc must run with colours off so diagnostics never load Jansi native code",
            ToolchainArgs.JVM_FLAGS.contains("-Dkotlin.colors.enabled=false"),
        )
        assertTrue(
            "Jansi must not abort a compile if its native library is missing",
            ToolchainArgs.JVM_FLAGS.contains("-Djansi.graceful=true"),
        )
    }
}
