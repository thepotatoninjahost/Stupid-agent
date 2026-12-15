package host.vorv.knowledge

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonObject
import host.vorv.data.VorvDatabase
import host.vorv.data.entity.KnowledgeEntry
import host.vorv.tools.MemoryRecallTool
import host.vorv.tools.ToolContext
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Audit finding 13 (0.9.52): memory_recall by id must never hand back a row
 * the owner deleted or a row a correction replaced.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class MemoryRecallActiveTest {

    private lateinit var db: VorvDatabase
    private val ctx = ToolContext(taskId = "t", iteration = 1, workspaceUri = null, confirm = null)

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, VorvDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() = db.close()

    private suspend fun seed(id: String, topic: String, content: String, supersedes: String? = null) {
        db.knowledgeDao().upsert(
            KnowledgeEntry(
                id = id,
                ts = System.currentTimeMillis(),
                topic = topic,
                content = content,
                source = "memory_write",
                citationType = "memory",
                confidence = 0.9f,
                supersedesId = supersedes,
            ),
        )
    }

    private fun recallById(id: String) = runBlocking {
        MemoryRecallTool(db).run(
            JsonObject().apply { addProperty("id", id) },
            ctx,
        )
    }

    @Test
    fun `recall by id refuses a forgotten row`() = runBlocking {
        seed("wifi", "wifi", "The wifi password is hunter2.")
        db.knowledgeDao().forget("wifi")

        val result = recallById("wifi")

        assertFalse("a forgotten row must not come back", result.ok)
        assertFalse("the secret must not be in the output", result.output.contains("hunter2"))
        assertTrue(
            "the error must say the memory is not active: ${result.error}",
            result.error.orEmpty().contains("forgotten", ignoreCase = true) ||
                result.error.orEmpty().contains("not active", ignoreCase = true) ||
                result.error.orEmpty().contains("deleted", ignoreCase = true),
        )
    }

    @Test
    fun `recall by id refuses a superseded row and returns the replacement`() = runBlocking {
        seed("old", "deployment-key", "The deployment key is old.keystore.")
        seed("new", "deployment-key", "The deployment key is new.keystore.", supersedes = "old")

        val old = recallById("old")
        assertFalse("a replaced row must not come back by its old id", old.ok)
        assertFalse("the old value must not be in the output", old.output.contains("old.keystore"))

        val current = recallById("new")
        assertTrue("the active replacement must still be readable: ${current.error}", current.ok)
        assertTrue(current.output.contains("new.keystore"))
    }
}
