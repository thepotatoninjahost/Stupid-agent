package host.vorv.forge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/**
 * #77: provision() deleted filesDir/forge/jvm before copying the payload in.
 * A failed or killed copy left the app with no Java runtime, and there was
 * nothing to roll back to. The fix builds the runtime in a sibling folder and
 * swaps it in only after it is complete.
 */
class ForgeRuntimePayloadTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun home() = File(tmp.root, "jvm")
    private fun stage() = File(tmp.root, "jvm.new")

    private fun oldRuntime() {
        File(home(), "lib").mkdirs()
        File(home(), "lib/modules").writeText("the old runtime")
        File(home(), "bin").mkdirs()
        File(home(), "bin/java").writeText("old java")
    }

    private fun modulesCheck(dir: File): String? =
        if (File(dir, "lib/modules").isFile) null else "payload incomplete: lib/modules missing"

    @Test
    fun `a payload copy that dies leaves the previous runtime in place`() {
        oldRuntime()

        val result = stageAndSwap(
            home = home(),
            stage = stage(),
            populate = { dir ->
                File(dir, "bin").mkdirs()
                File(dir, "bin/java").writeText("half a runtime")
                throw IOException("asset stream ended")
            },
            verify = ::modulesCheck,
        )

        assertTrue(result.isFailure)
        assertEquals(
            "the old runtime must survive a failed payload copy",
            "the old runtime",
            File(home(), "lib/modules").readText(),
        )
        assertEquals("old java", File(home(), "bin/java").readText())
        assertFalse("the failed staging copy must not be left behind", stage().exists())
    }

    @Test
    fun `an incomplete payload is refused and the old runtime is kept`() {
        oldRuntime()

        val result = stageAndSwap(
            home = home(),
            stage = stage(),
            populate = { dir -> File(dir, "bin").mkdirs() },
            verify = ::modulesCheck,
        )

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()!!.message!!.contains("lib/modules"))
        assertTrue(File(home(), "lib/modules").isFile)
        assertFalse(stage().exists())
    }

    @Test
    fun `a complete payload replaces the runtime as a whole`() {
        oldRuntime()

        val result = stageAndSwap(
            home = home(),
            stage = stage(),
            populate = { dir ->
                File(dir, "lib").mkdirs()
                File(dir, "lib/modules").writeText("the new runtime")
            },
            verify = ::modulesCheck,
        )

        assertTrue(result.exceptionOrNull()?.message, result.isSuccess)
        assertEquals("the new runtime", File(home(), "lib/modules").readText())
        assertFalse("the previous runtime must not be kept beside the new one", File(tmp.root, "jvm.old").exists())
        assertFalse(stage().exists())
    }

    @Test
    fun `a kill between the two renames recovers the previous runtime`() {
        oldRuntime()
        // The process died after moving the live runtime aside, before the new
        // one took its place.
        assertTrue(home().renameTo(File(tmp.root, "jvm.old")))

        stageAndSwap(
            home = home(),
            stage = stage(),
            populate = { throw IOException("no payload") },
            verify = ::modulesCheck,
        )

        assertTrue("the next call must put the previous runtime back", File(home(), "lib/modules").isFile)
    }
}
