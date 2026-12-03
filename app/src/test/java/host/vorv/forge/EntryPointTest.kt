package host.vorv.forge

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * #233: the template manifest launches `host.vorv.app.Main`. Checking that a
 * file called Main.java exists is not the same claim — a class in another
 * package built, signed and installed, then crashed at launch.
 */
class EntryPointTest {

    private fun tempDir(): File =
        Files.createTempDirectory("vorv-entry").toFile().apply { deleteOnExit() }

    @Test
    fun `the launcher class at host vorv app Main is accepted`() {
        val classes = tempDir()
        File(classes, "host/vorv/app").mkdirs()
        File(classes, "host/vorv/app/Main.class").writeBytes(byteArrayOf(1, 2, 3))
        assertNull(entryPointProblem(classes))
    }

    @Test
    fun `a Main in another package is refused`() {
        val classes = tempDir()
        File(classes, "org/example").mkdirs()
        File(classes, "org/example/Main.class").writeBytes(byteArrayOf(1, 2, 3))

        val problem = entryPointProblem(classes)
        assertNotNull("the APK's launcher would not exist", problem)
        assertTrue(problem!!.contains("host.vorv.app.Main"))
    }

    @Test
    fun `a source with no compiled Main is refused`() {
        val classes = tempDir()
        File(classes, "host/vorv/app").mkdirs()
        File(classes, "host/vorv/app/Other.class").writeBytes(byteArrayOf(1))
        assertNotNull(entryPointProblem(classes))
    }
}
