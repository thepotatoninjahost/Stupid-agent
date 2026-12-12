package host.vorv.tools

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonObject
import host.vorv.agent.ConsentDecision
import host.vorv.agent.ConsentPlan
import host.vorv.agent.ConsentRequest
import kotlinx.coroutines.runBlocking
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
 * docs/RULES.md: the folder reader has two places and reads both the same way.
 * These tests drive the real file tools against a real root file system on
 * disk, with no Activity and no running Linux.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ComputerFileToolsTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val linux get() = File(context.filesDir, "linux")
    private val rootfs get() = File(linux, "rootfs")

    /** proot binds this folder over /root, so a program's files land here. */
    private val home get() = File(linux, "home")

    @Before
    fun setUp() {
        linux.deleteRecursively()
    }

    private fun makeComputer() {
        File(rootfs, "etc").mkdirs()
        home.mkdirs()
        File(home, "todo.md").writeText("# Todo\nFix the release build.\n")
    }

    private fun input(vararg pairs: Pair<String, Any>): JsonObject {
        val obj = JsonObject()
        for ((k, v) in pairs) {
            when (v) {
                is String -> obj.addProperty(k, v)
                is Boolean -> obj.addProperty(k, v)
                else -> error("unsupported")
            }
        }
        return obj
    }

    private fun inputWithPlan(vararg pairs: Pair<String, Any>): JsonObject =
        input(*pairs).apply { add(ConsentPlan.FIELD, plan().get(ConsentPlan.FIELD)) }

    private fun plan(): JsonObject = JsonObject().apply {
        add(ConsentPlan.FIELD, JsonObject().apply {
            addProperty("what", "Write a note into Vorv's computer")
            addProperty("why", "The owner asked for the file")
            addProperty("touches", "/root/todo.md inside Vorv")
            addProperty("can_go_wrong", "The old file is replaced")
            addProperty("proof", "Read the file back")
        })
    }

    private fun ctx(decidePlan: (suspend (ConsentRequest) -> ConsentDecision)? = null) =
        ToolContext(taskId = "t", iteration = 1, workspaceUri = null, decidePlan = decidePlan)

    @Test
    fun `a file that exists only in Vorv's computer is listed`() = runBlocking {
        makeComputer()

        val result = FileListTool(context).run(
            input("place" to "computer", "path" to "/root"),
            ctx(),
        )

        assertTrue("listing must work: ${result.error}", result.ok)
        assertTrue(
            "the answer must carry the side and the real path: ${result.output}",
            result.output.startsWith("Vorv's computer · /root"),
        )
        assertTrue("the file must be there: ${result.output}", result.output.contains("/root/todo.md"))
    }

    @Test
    fun `that file is read through the same reader, and reading asks nothing`() = runBlocking {
        makeComputer()
        var asked = 0

        val result = FileReadTool(context).run(
            input("place" to "computer", "path" to "/root/todo.md"),
            ctx(decidePlan = { asked++; ConsentDecision.ALLOWED }),
        )

        assertTrue("reading must work: ${result.error}", result.ok)
        assertEquals(0, asked)
        assertTrue(result.output.contains("Vorv's computer · /root/todo.md"))
        assertTrue(result.output.contains("# Todo"))
        assertTrue(result.output.contains("Fix the release build."))
    }

    @Test
    fun `a write on the computer side still asks for the five-line plan`() = runBlocking {
        makeComputer()
        var seen: ConsentRequest? = null

        val result = FileWriteTool(context).run(
            inputWithPlan("place" to "computer", "path" to "/root/new.md", "content" to "hello"),
            ctx(decidePlan = { req -> seen = req; ConsentDecision.ALLOWED }),
        )

        assertTrue("the write must work: ${result.error}", result.ok)
        val block = seen?.plan?.block() ?: error("no plan was shown")
        assertTrue(block.contains("What I want to do:"))
        assertTrue(block.contains("Why I want to do it:"))
        assertTrue(block.contains("What it touches:"))
        assertTrue(block.contains("What can go wrong:"))
        assertTrue(block.contains("How I will prove it worked:"))
        assertEquals("hello", File(home, "new.md").readText())
    }

    @Test
    fun `a write with no plan is refused and nothing is written`() = runBlocking {
        makeComputer()
        var asked = 0

        val result = FileWriteTool(context).run(
            input("place" to "computer", "path" to "/root/no-plan.md", "content" to "x"),
            ctx(decidePlan = { asked++; ConsentDecision.ALLOWED }),
        )

        assertFalse("an unexplained write must not run", result.ok)
        assertEquals("no dialog for an unexplained action", 0, asked)
        assertFalse(File(home, "no-plan.md").exists())
    }

    @Test
    fun `when the computer is not set up the answer is one plain line, not an error`() =
        runBlocking {
            // No rootfs at all, exactly as on a build without the Linux payload.
            val result = FileListTool(context).run(
                input("place" to "computer", "path" to "/root"),
                ctx(),
            )

            assertTrue("this is not an error: ${result.error}", result.ok)
            assertTrue("it must name the side: ${result.output}", result.output.contains("Vorv's computer"))
            assertTrue("it must say it is not set up: ${result.output}", result.output.contains("not set up"))
        }

    @Test
    fun `the phone side still behaves exactly as before`() = runBlocking {
        // No workspace and no computer: the phone answer is today's answer,
        // which names the folder he must pick.
        val result = FileListTool(context).run(input("path" to ""), ctx())

        assertFalse(result.ok)
        assertEquals(
            "No workspace granted. Ask user to open Files tab and pick a folder.",
            result.error,
        )
    }
}
