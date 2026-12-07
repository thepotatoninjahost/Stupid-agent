package host.vorv.tools

import com.google.gson.JsonNull
import com.google.gson.JsonObject
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * A-18: `JsonNull.asString` throws. The file tools must report a missing
 * argument instead of letting that exception escape run().
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FileToolsJsonNullTest {

    private val context get() = RuntimeEnvironment.getApplication()

    private fun ctx() = ToolContext("t", 1, workspaceUri = "content://vorv-test/tree")

    @Test
    fun `a null read path is a missing path`() = runBlocking {
        val result = FileReadTool(context).run(
            JsonObject().apply { add("path", JsonNull.INSTANCE) },
            ctx(),
        )
        assertFalse(result.ok)
        assertEquals("missing path", result.error)
    }

    @Test
    fun `a null write path is a missing path`() = runBlocking {
        val result = FileWriteTool(context).run(
            JsonObject().apply {
                add("path", JsonNull.INSTANCE)
                addProperty("content", "x")
            },
            ctx(),
        )
        assertFalse(result.ok)
        assertEquals("missing path", result.error)
    }

    @Test
    fun `a null write content is missing content`() = runBlocking {
        val result = FileWriteTool(context).run(
            JsonObject().apply {
                addProperty("path", "a.txt")
                add("content", JsonNull.INSTANCE)
            },
            ctx(),
        )
        assertFalse(result.ok)
        assertEquals("missing content", result.error)
    }
}
