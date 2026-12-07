package host.vorv.tools

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * #139/#140: `input.get("x")?.asString`/`asLong` only handled an ABSENT value,
 * not an explicit JSON null — JsonNull.asString/asLong throws
 * UnsupportedOperationException, which escaped run() as a raw exception
 * instead of an honest failed ToolResult. Each of the three reads now treats
 * null exactly like absent.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class ComputerToolNullInputTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val tool = ComputerTool(context, PythonExecTool(context))
    private val ctx = ToolContext(taskId = "null-input", iteration = 1, workspaceUri = null)

    @Test
    fun `an explicit null code is the honest missing-code failure`() = runBlocking {
        val r = tool.run(
            JsonObject().apply {
                addProperty("kind", "js")
                add("code", JsonNull.INSTANCE)
            },
            ctx,
        )
        assertFalse(r.ok)
        assertEquals("code is required", r.error)
    }

    @Test
    fun `an explicit null kind is the honest missing-kind failure`() = runBlocking {
        val r = tool.run(
            JsonObject().apply {
                add("kind", JsonNull.INSTANCE)
                addProperty("code", "1 + 1")
            },
            ctx,
        )
        assertFalse(r.ok)
        assertEquals("kind is required (js or python)", r.error)
    }

    @Test
    fun `an explicit null timeout is the default, not a throw`() = runBlocking {
        // kind is checked after the budget; an unknown kind proves the budget
        // read returned instead of throwing out of the tool.
        val r = tool.run(
            JsonObject().apply {
                addProperty("kind", "nope")
                addProperty("code", "1 + 1")
                add("timeout_ms", JsonNull.INSTANCE)
            },
            ctx,
        )
        assertFalse(r.ok)
        assertTrue("unexpected failure: ${r.error}", r.error!!.contains("unknown kind 'nope'"))
    }
}
