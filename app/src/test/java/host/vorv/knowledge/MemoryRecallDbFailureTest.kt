package host.vorv.knowledge

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonObject
import host.vorv.data.VorvDatabase
import host.vorv.tools.MemoryRecallTool
import host.vorv.tools.ToolContext
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Extra fault found while re-reading docs/AUDIT-CORE.md (finding 13):
 * a memory database read failure must be reported, not turned into an empty
 * recall or an unhandled crash.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class MemoryRecallDbFailureTest {

    @Test
    fun `a closed memory database is an honest failure, not no memories`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, VorvDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        db.close()

        val result = MemoryRecallTool(db).run(
            JsonObject().apply { addProperty("query", "deployment key") },
            ToolContext(taskId = "t", iteration = 1, workspaceUri = null, confirm = null),
        )

        assertFalse("a database failure must not report success", result.ok)
        assertTrue(
            "the error must say the memory could not be read: ${result.error}",
            result.error.orEmpty().contains("memory", ignoreCase = true),
        )
        assertTrue("must not pretend nothing matched", !result.output.contains("No memories matched"))
    }
}
