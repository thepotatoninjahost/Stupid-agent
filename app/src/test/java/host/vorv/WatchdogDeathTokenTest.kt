package host.vorv

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * #177: the watchdog death token was a local `Binder` inside
 * `onServiceConnected`. After that callback returned nothing held the token,
 * so the garbage collector could finalize it and release its binder node while
 * Vorv was still alive. The watchdog's linkToDeath recipient then fired and
 * recorded a crash that never happened. The token must be held by a field of
 * the activity for the life of the binding.
 */
class WatchdogDeathTokenTest {

    private fun source(): String =
        listOf(
            File("src/main/java/host/vorv/MainActivity.kt"),
            File("app/src/main/java/host/vorv/MainActivity.kt"),
        ).firstOrNull { it.isFile }?.readText()
            ?: error("cannot find MainActivity.kt from ${File(".").absolutePath}")

    @Test
    fun `the death token is stored in an activity field, not a local`() {
        val text = source()
        assertTrue(
            "MainActivity must declare a holding field for the death token",
            Regex("""private\s+var\s+watchdogDeathToken\s*:\s*Binder\?\s*=\s*null""")
                .containsMatchIn(text),
        )
        assertTrue(
            "onServiceConnected must assign the token to that field before transacting",
            Regex("""val\s+token\s*=\s*Binder\(\)\s*\n\s*watchdogDeathToken\s*=\s*token""")
                .containsMatchIn(text),
        )
        assertFalse(
            "the token must be released when the activity is destroyed",
            !Regex("""watchdogDeathToken\s*=\s*null""").containsMatchIn(text),
        )
    }
}
