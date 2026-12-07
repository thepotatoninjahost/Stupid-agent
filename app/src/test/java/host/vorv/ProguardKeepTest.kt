package host.vorv

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * #222: `HealingAgent` is listed by name in `PatchRegistry.DISPATCH_BASES` and
 * resolved reflectively by self_fix. R8 renames classes whose names are only
 * used as strings, so a release build without a keep rule stops being able to
 * heal the healer — and debug builds hide it because R8 does not run there.
 */
class ProguardKeepTest {

    private fun rules(): String {
        val file = listOf(
            File("proguard-rules.pro"),
            File("app/proguard-rules.pro"),
        ).firstOrNull { it.isFile }
            ?: error("proguard-rules.pro not found from ${File(".").absolutePath}")
        return file.readText()
    }

    @Test
    fun `the healer class and its api survive obfuscation`() {
        val rules = rules()
        assertTrue(
            "HealingAgent is named in DISPATCH_BASES and must not be renamed",
            rules.contains("-keep class host.vorv.healer.HealingAgent"),
        )
        assertTrue(
            "the patch engine calls HealerApi by name and must not lose it",
            rules.contains("-keep class host.vorv.healer.HealerApi"),
        )
    }
}
