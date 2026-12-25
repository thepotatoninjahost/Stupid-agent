package host.vorv.tools

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonObject
import host.vorv.data.VorvDatabase
import host.vorv.data.entity.KnowledgeEntry
import host.vorv.data.entity.KnowledgeNodeEntity
import host.vorv.knowledge.Embedder
import host.vorv.knowledge.KnowledgeWebMeaning
import host.vorv.knowledge.MemoryMeaningIndex
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * ORDER 6 relation: "near each other" is a relation over the NVIDIA vectors
 * already stored on the phone. It must still be found when the cloud is out of
 * reach — only a new question or a missing vector needs the cloud.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MemoryRule6OfflineNearTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var db: VorvDatabase
    private val ctx = ToolContext(taskId = "t", iteration = 1, workspaceUri = null, confirm = null)

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, VorvDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() = db.close()

    /** Same two axes as MemoryRule6Test, but every cloud call after indexing fails. */
    private class OfflineAfterIndex : Embedder {
        var offline = false
        override suspend fun model() = "rule6-offline-1"
        override suspend fun embed(texts: List<String>, query: Boolean): List<FloatArray> {
            if (offline) throw host.vorv.knowledge.MeaningUnavailable("timeout")
            return texts.map { text ->
                val words = text.lowercase().split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() }.toSet()
                val food = if (words.any {
                        it in setOf(
                            "chef", "cook", "stirred", "simmered", "arborio", "rice", "saffron",
                            "parmesan", "creamy", "grain", "dish", "cheddar", "herbs",
                        )
                    }) 1f else 0f
                val vehicle = if (words.any { it in setOf("car", "vehicle", "van", "drive") }) 1f else 0f
                floatArrayOf(food, vehicle, 0.01f)
            }
        }
    }

    @Test
    fun `memory_recall near in meaning works from stored vectors when the cloud times out`() = runBlocking {
        val embedder = OfflineAfterIndex()
        db.knowledgeDao().upsert(
            KnowledgeEntry(
                id = "r6-off-risotto", topic = "risotto",
                content = "The chef stirred arborio rice with saffron and parmesan.",
                source = "memory_write", citationType = "memory",
            ),
        )
        db.knowledgeDao().upsert(
            KnowledgeEntry(
                id = "r6-off-recipe", topic = "recipe",
                content = "The cook simmered a creamy grain dish with cheddar and herbs.",
                source = "memory_write", citationType = "memory",
            ),
        )
        val index = MemoryMeaningIndex(db, embedder)
        index.index(db.knowledgeDao().activeAll())
        // A third active note with no stored vector makes the old near() call
        // the cloud for catch-up, which now times out.
        db.knowledgeDao().upsert(
            KnowledgeEntry(
                id = "r6-off-unindexed", topic = "later",
                content = "A note written while the cloud was away.",
                source = "memory_write", citationType = "memory",
            ),
        )
        embedder.offline = true

        val a = host.vorv.knowledge.KnowledgeGraph.tokenize(
            "The chef stirred arborio rice with saffron and parmesan.",
        ).toSet()
        val b = host.vorv.knowledge.KnowledgeGraph.tokenize(
            "The cook simmered a creamy grain dish with cheddar and herbs.",
        ).toSet()
        assertEquals("the pair must share content words", emptySet<String>(), a.intersect(b).filter {
            it !in setOf("the", "and", "with", "a")
        }.toSet())

        val tool = MemoryRecallTool(db, index, { true })
        val r = tool.run(JsonObject().apply { addProperty("query", "recipe") }, ctx)

        assertTrue(r.ok)
        assertTrue("the stored near relation must still be shown:\n${r.output}", r.output.contains("near in meaning"))
        assertTrue("the no-shared-word note must be found near:\n${r.output}", r.output.contains("saffron") || r.output.contains("arborio"))
    }

    @Test
    fun `memory_web near relation works from stored vectors when the cloud times out`() = runBlocking {
        val embedder = OfflineAfterIndex()
        val dao = db.knowledgeGraphDao()
        dao.upsertNode(
            KnowledgeNodeEntity(
                id = "r6-web-off-risotto", kind = "fact", topic = "risotto",
                content = "The chef stirred arborio rice with saffron and parmesan.",
                source = "memory_write", salience = 0.9f,
            ),
        )
        dao.upsertNode(
            KnowledgeNodeEntity(
                id = "r6-web-off-recipe", kind = "fact", topic = "recipe",
                content = "The cook simmered a creamy grain dish with cheddar and herbs.",
                source = "memory_write", salience = 0.9f,
            ),
        )
        val web = KnowledgeWebMeaning(db, embedder)
        val listed = dao.activeNodes()
        web.indexNodes(listed)
        // One active node without a vector makes the old nearNodes() call the
        // cloud for catch-up, which now times out.
        dao.upsertNode(
            KnowledgeNodeEntity(
                id = "r6-web-off-unindexed", kind = "fact", topic = "later",
                content = "A note written while the cloud was away.",
                source = "memory_write", salience = 0.5f,
            ),
        )
        embedder.offline = true

        val tool = MemoryWebTool(dao, web)
        val r = tool.run(
            JsonObject().apply {
                addProperty("action", "node")
                addProperty("id", "r6-web-off-recipe")
            },
            ctx,
        )

        assertTrue(r.ok)
        assertTrue("the stored near relation must still be shown:\n${r.output}", r.output.contains("near in meaning"))
        assertTrue("the no-shared-word node must be found near:\n${r.output}", r.output.contains("risotto"))
    }
}
