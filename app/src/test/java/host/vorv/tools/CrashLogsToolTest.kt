package host.vorv.tools

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonObject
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
 * A-76: `crash_logs` may read only inside its two evidence folders.
 *
 * The pre-fix code tested the allow-list on the raw string before resolving
 * the path, so `crash_logs/../healer/x` passed and the file was read from
 * outside both evidence folders. These tests pin the resolved-path,
 * path-component check and the explicit `..` rejection; the sibling case
 * pins that a shared name prefix is not a descendant.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class CrashLogsToolTest {

    private lateinit var extDir: File
    private lateinit var tool: CrashLogsTool

    @Before
    fun setUp() {
        val context: Context = ApplicationProvider.getApplicationContext()
        extDir = requireNotNull(context.getExternalFilesDir(null)) { "external files dir unavailable" }
        File(extDir, "crash_logs").mkdirs()
        File(extDir, "watchdog").mkdirs()
        tool = CrashLogsTool(context)
    }

    private fun read(path: String): ToolResult = runBlocking {
        tool.run(
            JsonObject().apply {
                addProperty("action", "read")
                addProperty("path", path)
            },
            ToolContext(taskId = "test", iteration = 1, workspaceUri = null),
        )
    }

    // A-77: a long report is read in parts by this same tool; the old message
    // sent the model to shell/python, neither of which can reach this folder.
    @Test
    fun `a long report can be read from an offset`() {
        val f = File(extDir, "crash_logs/long.txt")
        f.writeText("a".repeat(60_000) + "TAIL")

        val first = read("crash_logs/long.txt")
        assertTrue("the first part says how to continue: ${first.output.takeLast(200)}",
            first.output.contains("offset=50000"))

        val second = runBlocking {
            tool.run(
                JsonObject().apply {
                    addProperty("action", "read")
                    addProperty("path", "crash_logs/long.txt")
                    addProperty("offset", 50_000)
                },
                ToolContext(taskId = "test", iteration = 1, workspaceUri = null),
            )
        }
        assertTrue(second.ok)
        assertTrue("the tail is reachable: ${second.output.takeLast(80)}", second.output.endsWith("TAIL"))
    }

    @Test
    fun `a valid crash report is still readable`() {
        File(extDir, "crash_logs/report.txt").writeText("java.lang.IllegalStateException\n")
        val result = read("crash_logs/report.txt")
        assertTrue(result.error, result.ok)
        assertTrue(result.output.contains("IllegalStateException"))
    }

    @Test
    fun `a valid watchdog detection is still readable`() {
        File(extDir, "watchdog/crash_detected_1.txt").writeText("watchdog evidence\n")
        val result = read("watchdog/crash_detected_1.txt")
        assertTrue(result.error, result.ok)
        assertTrue(result.output.contains("watchdog evidence"))
    }

    @Test
    fun `a dot-dot that escapes into another evidence folder is refused`() {
        File(extDir, "healer").mkdirs()
        File(extDir, "healer/diag.txt").writeText("SECRET")

        val result = read("crash_logs/../healer/diag.txt")

        assertFalse("the traversal must be refused", result.ok)
        assertFalse("the target's content must not be returned", result.output.contains("SECRET"))
        assertEquals("Not a readable crash path: crash_logs/../healer/diag.txt (use action=list to see valid paths)", result.error)
    }

    @Test
    fun `a sibling sharing the root's name prefix is refused`() {
        val parent = requireNotNull(extDir.parentFile) { "external files dir has no parent" }
        val sibling = File(parent, extDir.name + "-evidence").apply { mkdirs() }
        File(sibling, "secret.txt").writeText("SECRET")

        val result = read("crash_logs/../${sibling.name}/secret.txt")

        assertFalse("a shared name prefix must not pass as the root", result.ok)
        assertFalse("the sibling's content must not be returned", result.output.contains("SECRET"))
    }

    @Test
    fun `a dot-dot that resolves back inside is still refused`() {
        File(extDir, "crash_logs/report.txt").writeText("evidence")

        val result = read("crash_logs/../crash_logs/report.txt")

        assertFalse("any '..' segment is outside the accepted shape", result.ok)
        assertFalse(result.output.contains("evidence"))
    }
}
