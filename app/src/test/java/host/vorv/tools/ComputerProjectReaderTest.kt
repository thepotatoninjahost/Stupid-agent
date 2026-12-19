package host.vorv.tools

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonObject
import host.vorv.project.ComputerFiles
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * docs/RULES.md rule 14: the project reader must reach the projects Vorv built
 * on its own computer (`filesDir/computer/projects`), and a failed read must
 * not be reported as "File not found".
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ComputerProjectReaderTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val linux get() = File(context.filesDir, "linux")
    private val rootfs get() = File(linux, "rootfs")
    private val home get() = File(linux, "home")
    private val projects get() = File(context.filesDir, "computer/projects")

    @Before
    fun setUp() {
        linux.deleteRecursively()
        File(context.filesDir, "computer").deleteRecursively()
    }

    @After
    fun tearDown() {
        linux.deleteRecursively()
        File(context.filesDir, "computer").deleteRecursively()
    }

    private fun input(vararg pairs: Pair<String, String>): JsonObject =
        JsonObject().apply { pairs.forEach { (k, v) -> addProperty(k, v) } }

    private fun ctx() = ToolContext(taskId = "t", iteration = 1, workspaceUri = null)

    @Test
    fun `a built app project on Vorv's computer is listed and read`() = runBlocking {
        File(rootfs, "etc").mkdirs()
        home.mkdirs()
        File(projects, "notesapp/src").mkdirs()
        File(projects, "notesapp/src/Main.kt").writeText("fun main() = println(\"notes\")\n")

        val files = ComputerFiles.forApp(context.filesDir)
        assertTrue("projects must be visible at /projects", files.list(ComputerFiles.ROOT).any { it.path == "/projects" && it.isDir })
        assertTrue(files.list("/projects").any { it.path == "/projects/notesapp" })
        assertEquals(
            "fun main() = println(\"notes\")\n",
            files.read("/projects/notesapp/src/Main.kt"),
        )

        val read = FileReadTool(context).run(
            input("place" to "computer", "path" to "/projects/notesapp/src/Main.kt"),
            ctx(),
        )
        assertTrue("the project file must be readable through file_read: ${read.error}", read.ok)
        assertTrue(read.output.contains("fun main()"))

        val listed = FileListTool(context).run(
            input("place" to "computer", "path" to "/projects"),
            ctx(),
        )
        assertTrue(listed.ok)
        assertTrue("the project folder must be listed: ${listed.output}", listed.output.contains("/projects/notesapp"))
    }

    @Test
    fun `a path cannot climb out through projects`() {
        File(projects, "notesapp").mkdirs()
        File(context.filesDir, "computer/outside.txt").writeText("not yours")
        val files = ComputerFiles.forApp(context.filesDir)
        assertEquals(null, files.resolve("/projects/../outside.txt"))
        assertEquals(null, files.resolve("/projects/notesapp/../../outside.txt"))
    }

    @Test
    fun `a folder read failure is not reported as file not found`() = runBlocking {
        File(rootfs, "etc").mkdirs()
        home.mkdirs()
        File(home, "folder").mkdirs()

        val result = FileReadTool(context).run(
            input("place" to "computer", "path" to "/root/folder"),
            ctx(),
        )

        assertFalse(result.ok)
        val error = result.error.orEmpty()
        assertFalse("a failed read must not claim the path is missing: $error", error.contains("File not found", ignoreCase = true))
        assertTrue("the failure must name what was wrong: $error", error.contains("folder", ignoreCase = true) || error.contains("directory", ignoreCase = true) || error.contains("not a file", ignoreCase = true))
    }
}
