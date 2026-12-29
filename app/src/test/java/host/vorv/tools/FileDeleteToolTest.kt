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
 * file_delete — the tool Vorv did not have.
 *
 * The field failure: the owner asked Vorv to "delete the wifi scanner" and
 * Vorv had no tool that could delete anything, so it read files over and over
 * until its budget ran out.
 *
 * These tests cover the two sides of the new tool on Vorv's own computer:
 *  - a delete without the five plain lines deletes nothing;
 *  - a denied approval deletes nothing;
 *  - an approved delete really removes the file and says how much;
 *  - a folder needs recursive=true.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class FileDeleteToolTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val linux get() = File(context.filesDir, "linux")
    private val rootfs get() = File(linux, "rootfs")
    private val home get() = File(linux, "home")

    @Before
    fun setUp() {
        linux.deleteRecursively()
        File(rootfs, "etc").mkdirs()
        home.mkdirs()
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

    private fun plan(): JsonObject = JsonObject().apply {
        add(ConsentPlan.FIELD, JsonObject().apply {
            addProperty("what", "Delete the wifi scanner folder")
            addProperty("why", "The owner asked for it")
            addProperty("touches", "/root/wifi-scanner inside Vorv's computer")
            addProperty("can_go_wrong", "The scanner source is gone for good")
            addProperty("proof", "List /root and see the folder is not there")
        })
    }

    private fun inputWithPlan(vararg pairs: Pair<String, Any>): JsonObject =
        input(*pairs).apply { add(ConsentPlan.FIELD, plan().get(ConsentPlan.FIELD)) }

    private fun ctx(decidePlan: (suspend (ConsentRequest) -> ConsentDecision)? = null) =
        ToolContext(taskId = "t", iteration = 1, workspaceUri = null, decidePlan = decidePlan)

    @Test
    fun `an approved delete really removes the file and says how much`() = runBlocking {
        File(home, "todo.md").writeText("x")
        var seen: ConsentRequest? = null

        val result = FileDeleteTool(context).run(
            inputWithPlan("place" to "computer", "path" to "/root/todo.md"),
            ctx(decidePlan = { req -> seen = req; ConsentDecision.ALLOWED }),
        )

        assertTrue("the delete must work: ${result.error}", result.ok)
        assertFalse("the file must be gone", File(home, "todo.md").exists())
        assertTrue("the answer must name the file: ${result.output}", result.output.contains("todo.md"))
        assertTrue("the answer must count what went: ${result.output}", result.output.contains("1 file"))
        // The five plain lines reached the owner.
        val block = seen?.plan?.block() ?: error("no plan was shown")
        assertTrue(block.contains("What I want to do:"))
        assertTrue(block.contains("How I will prove it worked:"))
        assertEquals("file", result.citation?.type)
    }

    @Test
    fun `a delete with no plan deletes nothing and asks no one`() = runBlocking {
        File(home, "todo.md").writeText("x")
        var asked = 0

        val result = FileDeleteTool(context).run(
            input("place" to "computer", "path" to "/root/todo.md"),
            ctx(decidePlan = { asked++; ConsentDecision.ALLOWED }),
        )

        assertFalse("an unexplained delete must not run", result.ok)
        assertEquals("no dialog for an unexplained action", 0, asked)
        assertTrue("the file must survive: ${result.error}", File(home, "todo.md").exists())
    }

    @Test
    fun `a denied approval deletes nothing`() = runBlocking {
        File(home, "todo.md").writeText("x")

        val result = FileDeleteTool(context).run(
            inputWithPlan("place" to "computer", "path" to "/root/todo.md"),
            ctx(decidePlan = { ConsentDecision.DENIED }),
        )

        assertFalse("a denied delete must not run", result.ok)
        assertTrue("the file must survive", File(home, "todo.md").exists())
        assertTrue("the answer must say nothing was deleted: ${result.error}",
            result.error!!.contains("DENIED"))
    }

    @Test
    fun `a folder needs recursive and is kept whole without it`() = runBlocking {
        val dir = File(home, "wifi-scanner/src").apply { mkdirs() }
        File(dir, "WifiScanner.java").writeText("class WifiScanner {}")

        val result = FileDeleteTool(context).run(
            inputWithPlan("place" to "computer", "path" to "/root/wifi-scanner"),
            ctx(decidePlan = { ConsentDecision.ALLOWED }),
        )

        assertFalse("a folder must not go without recursive", result.ok)
        assertTrue("the answer must say how to do it: ${result.error}",
            result.error!!.contains("recursive=true"))
        assertTrue("the folder must survive", File(home, "wifi-scanner").exists())
        assertTrue("its contents must survive", File(dir, "WifiScanner.java").exists())
    }

    @Test
    fun `a folder with recursive is removed with everything inside it`() = runBlocking {
        val dir = File(home, "wifi-scanner/src").apply { mkdirs() }
        File(dir, "WifiScanner.java").writeText("class WifiScanner {}")

        val result = FileDeleteTool(context).run(
            inputWithPlan("place" to "computer", "path" to "/root/wifi-scanner", "recursive" to true),
            ctx(decidePlan = { ConsentDecision.ALLOWED }),
        )

        assertTrue("the delete must work: ${result.error}", result.ok)
        assertFalse("the folder must be gone", File(home, "wifi-scanner").exists())
    }

    @Test
    fun `a path that is not there is reported as not found and deletes nothing`() = runBlocking {
        var asked = 0

        val result = FileDeleteTool(context).run(
            inputWithPlan("place" to "computer", "path" to "/root/nothing-here.md"),
            ctx(decidePlan = { asked++; ConsentDecision.ALLOWED }),
        )

        assertFalse(result.ok)
        assertTrue("the answer must say not found: ${result.error}", result.error!!.contains("Not found"))
        assertEquals("the owner is not asked about a path that is not there", 0, asked)
    }

    @Test
    fun `the guest home itself is never deleted`() = runBlocking {
        File(home, "keep.md").writeText("keep")

        val result = FileDeleteTool(context).run(
            inputWithPlan("place" to "computer", "path" to "/root", "recursive" to true),
            ctx(decidePlan = { ConsentDecision.ALLOWED }),
        )

        assertFalse("the home must not be deleted", result.ok)
        assertTrue("the home must survive", home.exists())
        assertTrue("its files must survive", File(home, "keep.md").exists())
    }
}
