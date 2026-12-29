package host.vorv.tools

import android.app.Application
import androidx.documentfile.provider.DocumentFile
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
 * file_delete on the PHONE side (the folder granted in the Files tab).
 *
 * The computer side is covered in FileDeleteToolTest. This file covers the
 * SAF side of the same tool, through the same code path the tool runs:
 * `deleteFromDocument` -> `deleteTree`.
 *
 * Plain JVM/Robolectric: `DocumentFile.fromFile` wraps a java.io.File as a
 * RawDocumentFile, whose findFile/listFiles/delete are real File operations.
 * That exercises the TREE mechanics (children before parents, counts, refusal
 * without recursive) without needing a device or a real storage provider.
 * The provider-specific parts (tree URIs, revoked grants) are not covered here
 * and must be checked on the owner's phone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class FileDeletePhoneTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private lateinit var workspace: File

    @Before
    fun setUp() {
        workspace = File(context.cacheDir, "workspace").apply {
            deleteRecursively()
            mkdirs()
        }
    }

    private fun plan(): ConsentPlan = ConsentPlan.parse(
        JsonObject().apply {
            addProperty("what", "Delete the wifi scanner")
            addProperty("why", "The owner asked for it")
            addProperty("touches", "wifi-scanner inside the granted folder")
            addProperty("can_go_wrong", "The scanner source is gone for good")
            addProperty("proof", "List the folder and see it is not there")
        },
    )!!

    private fun ctx(decidePlan: (suspend (ConsentRequest) -> ConsentDecision)? = null) =
        ToolContext(taskId = "t", iteration = 1, workspaceUri = "content://test/tree", decidePlan = decidePlan)

    @Test
    fun `an approved delete removes the file and counts it`() = runBlocking {
        File(workspace, "todo.md").writeText("x")
        val root = DocumentFile.fromFile(workspace)
        val target = navigateDocument(root, "todo.md")
        assertTrue("the file must be found: $target", target != null)

        val result = deleteFromDocument(
            path = "todo.md",
            recursive = false,
            target = target,
            consentPlan = plan(),
            ctx = ctx(decidePlan = { ConsentDecision.ALLOWED }),
            t0 = System.currentTimeMillis(),
        )

        assertTrue("the delete must work: ${result.error}", result.ok)
        assertFalse("the file must be gone", File(workspace, "todo.md").exists())
        assertTrue("the answer must count what went: ${result.output}", result.output.contains("1 file"))
        assertEquals("file", result.citation?.type)
    }

    @Test
    fun `a folder without recursive is refused and kept whole`() = runBlocking {
        File(workspace, "wifi-scanner/src").mkdirs()
        File(workspace, "wifi-scanner/src/WifiScanner.java").writeText("class A {}")
        val root = DocumentFile.fromFile(workspace)
        val target = navigateDocument(root, "wifi-scanner")

        val result = deleteFromDocument(
            path = "wifi-scanner",
            recursive = false,
            target = target,
            consentPlan = plan(),
            ctx = ctx(decidePlan = { ConsentDecision.ALLOWED }),
            t0 = System.currentTimeMillis(),
        )

        assertFalse("a folder must not go without recursive", result.ok)
        assertTrue("the answer must say how to do it: ${result.error}", result.error!!.contains("recursive=true"))
        assertTrue("the folder must survive", File(workspace, "wifi-scanner").exists())
        assertTrue(
            "its contents must survive",
            File(workspace, "wifi-scanner/src/WifiScanner.java").exists(),
        )
    }

    @Test
    fun `a folder with recursive is removed with everything inside it`() = runBlocking {
        File(workspace, "wifi-scanner/src").mkdirs()
        File(workspace, "wifi-scanner/src/WifiScanner.java").writeText("class A {}")
        val root = DocumentFile.fromFile(workspace)
        val target = navigateDocument(root, "wifi-scanner")

        val result = deleteFromDocument(
            path = "wifi-scanner",
            recursive = true,
            target = target,
            consentPlan = plan(),
            ctx = ctx(decidePlan = { ConsentDecision.ALLOWED }),
            t0 = System.currentTimeMillis(),
        )

        assertTrue("the delete must work: ${result.error}", result.ok)
        assertFalse("the folder must be gone", File(workspace, "wifi-scanner").exists())
        assertTrue("the count must be honest: ${result.output}", result.output.contains("1 file"))
        assertTrue("the count must be honest: ${result.output}", result.output.contains("2 folder"))
    }

    @Test
    fun `a denied approval deletes nothing`() = runBlocking {
        File(workspace, "todo.md").writeText("x")
        val root = DocumentFile.fromFile(workspace)
        val target = navigateDocument(root, "todo.md")

        val result = deleteFromDocument(
            path = "todo.md",
            recursive = false,
            target = target,
            consentPlan = plan(),
            ctx = ctx(decidePlan = { ConsentDecision.DENIED }),
            t0 = System.currentTimeMillis(),
        )

        assertFalse(result.ok)
        assertTrue("the file must survive", File(workspace, "todo.md").exists())
        assertTrue("the answer must say nothing was deleted: ${result.error}", result.error!!.contains("DENIED"))
    }

    @Test
    fun `no plan deletes nothing and asks no one`() = runBlocking {
        File(workspace, "todo.md").writeText("x")
        val root = DocumentFile.fromFile(workspace)
        val target = navigateDocument(root, "todo.md")
        var asked = 0

        val result = deleteFromDocument(
            path = "todo.md",
            recursive = false,
            target = target,
            consentPlan = null,
            ctx = ctx(decidePlan = { asked++; ConsentDecision.ALLOWED }),
            t0 = System.currentTimeMillis(),
        )

        assertFalse("an unexplained delete must not run", result.ok)
        assertEquals("no dialog for an unexplained action", 0, asked)
        assertTrue("the file must survive: ${result.error}", File(workspace, "todo.md").exists())
    }

    @Test
    fun `a path that is not there is reported as not found and deletes nothing`() = runBlocking {
        val root = DocumentFile.fromFile(workspace)
        val target = navigateDocument(root, "nothing-here.md")
        assertTrue("there is no such file", target == null)

        val result = deleteFromDocument(
            path = "nothing-here.md",
            recursive = false,
            target = target,
            consentPlan = plan(),
            ctx = ctx(decidePlan = { ConsentDecision.ALLOWED }),
            t0 = System.currentTimeMillis(),
        )

        assertFalse(result.ok)
        assertTrue("the answer must say not found: ${result.error}", result.error!!.contains("not found"))
    }

    @Test
    fun `a nested path is walked to the file inside it`() = runBlocking {
        File(workspace, "wifi-scanner/src").mkdirs()
        File(workspace, "wifi-scanner/src/WifiScanner.java").writeText("class A {}")
        val root = DocumentFile.fromFile(workspace)

        val target = navigateDocument(root, "wifi-scanner/src/WifiScanner.java")
        assertTrue("the nested file must be found", target != null)

        val result = deleteFromDocument(
            path = "wifi-scanner/src/WifiScanner.java",
            recursive = false,
            target = target,
            consentPlan = plan(),
            ctx = ctx(decidePlan = { ConsentDecision.ALLOWED }),
            t0 = System.currentTimeMillis(),
        )

        assertTrue("the delete must work: ${result.error}", result.ok)
        assertFalse(
            "the file must be gone",
            File(workspace, "wifi-scanner/src/WifiScanner.java").exists(),
        )
        assertTrue("its folder must survive", File(workspace, "wifi-scanner/src").exists())
    }
}
