package host.vorv.forge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files

/**
 * #81: the signed APK was copied with `copyTo` straight onto the deliverable,
 * so a kill mid-copy left a truncated APK inside the project — exactly what
 * native_test would install next. The deliverable is now replaced by rename
 * after a synced copy into a sibling file.
 */
class DeliverApkTest {

    private fun tempDir(): File =
        Files.createTempDirectory("vorv-deliver").toFile().apply { deleteOnExit() }

    @Test
    fun `a copy that dies halfway leaves the previous apk intact`() {
        val dir = tempDir()
        val previous = File(dir, "app.apk").apply { writeText("the old app") }
        val signed = File(dir, "signed.apk").apply { writeText("the new app") }

        val error = deliverApk(signed, previous) { _, part ->
            part.writeText("the ne")
            throw IOException("killed mid-copy")
        }

        assertNotNull("a failed delivery must be reported", error)
        assertEquals("the previous APK must still be the whole previous APK", "the old app", previous.readText())
        assertFalse("no partial file may be left behind", File(dir, "app.apk.part").exists())
    }

    @Test
    fun `a completed copy replaces the deliverable`() {
        val dir = tempDir()
        val previous = File(dir, "app.apk").apply { writeText("the old app") }
        val signed = File(dir, "signed.apk").apply { writeText("the new app") }

        assertNull(deliverApk(signed, previous))

        assertEquals("the new app", previous.readText())
        assertFalse(File(dir, "app.apk.part").exists())
    }
}
