package host.vorv.forge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * #76: the inventory cache key was `payload.lastModified()`, which is 0 both
 * when the stamp file is missing and when it exists but cannot be read — two
 * different payload states sharing one cache entry. The key now names the
 * state, so a change from "missing" to "unreadable" (or back) re-runs the
 * inventory check instead of reusing the other state's answer.
 */
class ForgeProbeCacheKeyTest {

    private fun tempDir(): File =
        Files.createTempDirectory("vorv-probe-stamp").toFile().apply { deleteOnExit() }

    @Test
    fun `missing unreadable and readable payloads get three different stamps`() {
        val dir = tempDir()
        val payload = File(dir, "payload")

        val missing = ForgeProbe.payloadStamp(payload)
        assertEquals("missing", missing)

        // A directory exists but can never be read as the stamp file; its
        // lastModified() is 0 just like a missing file's.
        assertTrue(payload.mkdirs())
        val unreadable = ForgeProbe.payloadStamp(payload)
        assertTrue("a directory must not share the missing stamp: $unreadable", unreadable.startsWith("unreadable:"))

        assertTrue(payload.delete())
        payload.writeText("manifest-revision")
        payload.setLastModified(0L)
        val readable = ForgeProbe.payloadStamp(payload)
        assertTrue("a readable stamp keeps its identity even at mtime 0: $readable", readable.startsWith("file:"))
        assertTrue(readable.contains(":0:"))

        assertEquals(
            "each payload state must have its own cache entry",
            3,
            setOf(missing, unreadable, readable).size,
        )
        assertNotEquals(missing, unreadable)
        assertNotEquals(unreadable, readable)
    }
}
