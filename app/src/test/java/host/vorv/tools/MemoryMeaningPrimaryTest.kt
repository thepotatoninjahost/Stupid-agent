package host.vorv.tools

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonObject
import host.vorv.data.VorvDatabase
import host.vorv.data.entity.KnowledgeEntry
import host.vorv.knowledge.MeaningRecall
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * docs/RULES.md rule 5: memory is found by meaning. A word match must not take
 * the only result slot from the meaning match.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class MemoryMeaningPrimaryTest {

    private lateinit var db: VorvDatabase
    private val ctx = ToolContext(taskId = "t", iteration = 1, workspaceUri = null)

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, VorvDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() = db.close()

    /** The cloud stand-in: "vehicle" means the blue estate note. */
    private inner class VehicleMeaning : MeaningRecall {
        override suspend fun index(entries: List<KnowledgeEntry>) = Unit
        override suspend fun search(query: String, limit: Int): List<Pair<KnowledgeEntry, Float>> {
            if (!query.contains("vehicle", ignoreCase = true)) return emptyList()
            return db.knowledgeDao().activeRecent(500)
                .filter { it.content.contains("blue estate") }
                .map { it to 0.91f }
                .take(limit)
        }
    }

    private fun note(topic: String, content: String) = runBlocking {
        db.knowledgeDao().upsert(
            KnowledgeEntry(topic = topic, content = content, source = "memory_write", citationType = "memory"),
        )
    }

    private fun recall(query: String, limit: Int): String = runBlocking {
        MemoryRecallTool(db, meaning = VehicleMeaning(), meaningEnabled = { true }).run(
            JsonObject().apply {
                addProperty("query", query)
                addProperty("limit", limit)
            },
            ctx,
        ).output
    }

    @Test
    fun `meaning match keeps the first slot when word match fills the limit`() {
        note("car", "The car is a blue estate parked in the garage.")
        note("report", "The vehicle report is due on Friday.")
        val out = recall("vehicle report", limit = 1)
        assertTrue("the meaning match must not be crowded out by the word match:\n$out", out.contains("blue estate"))
    }

    @Test
    fun `an exact identifier is still found directly`() {
        note("config", "Set token ERR_404 in the config file.")
        val out = recall("ERR_404", limit = 5)
        assertTrue("an exact identifier must still be returned:\n$out", out.contains("ERR_404"))
    }
}
