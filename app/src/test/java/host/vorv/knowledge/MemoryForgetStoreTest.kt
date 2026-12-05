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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The real Room store and the real tools: an explicit forget retires the row
 * it names from active recall and from the web, keeps both for audit, and
 * never guesses when the request could mean more than one memory.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class MemoryForgetStoreTest {

    private lateinit var db: VorvDatabase
    private lateinit var learner: MemoryLearner
    private val ctx = ToolContext(taskId = "t", iteration = 1, workspaceUri = null, confirm = null)

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, VorvDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        learner = MemoryLearner(db.knowledgeGraphDao(), db.knowledgeDao())
    }

    @After
    fun tearDown() = db.close()

    private suspend fun seed(topic: String, content: String, id: String = "k-1") {
        db.knowledgeDao().upsert(
            KnowledgeEntry(
                id = id,
                ts = System.currentTimeMillis() - 10_000,
                topic = topic,
                content = content,
                source = "memory_write",
                citationType = "memory",
                confidence = 0.9f,
            ),
        )
    }

    private fun recall(query: String) = runBlocking {
        MemoryRecallTool(db).run(
            JsonObject().apply {
                addProperty("query", query)
                addProperty("limit", 5)
            },
            ctx,
        ).output
    }

    @Test
    fun `forget retires the named row from recall and keeps it for audit`() = runBlocking {
        seed("wifi", "The wifi password is hunter2.")
        val retired = learner.ingestUserMessage("Forget that the wifi password is hunter2")
        assertEquals(listOf("k-1"), retired)

        // Retained, marked, and gone from every active path.
        val row = db.knowledgeDao().get("k-1")
        assertNotNull(row)
        assertNotNull("the row must carry a forgottenAt timestamp", row!!.forgottenAt)
        assertTrue(db.knowledgeDao().searchFtsActive("\"wifi\"*", 10).isEmpty())
        assertTrue(db.knowledgeDao().activeRecent(10).isEmpty())
        val out = recall("wifi password")
        assertTrue(out, out.contains("No memories matched"))
    }

    @Test
    fun `forget retires the matching node so the web cannot wake it`() = runBlocking {
        learner.ingestUserMessage("Remember that the garage code is 4488")
        val node = db.knowledgeGraphDao().recentNodes(10).single()
        assertTrue(node.content.contains("4488"))

        learner.ingestUserMessage("Forget that the garage code is 4488")

        assertEquals(
            "the node is retained with a marker",
            node.id,
            db.knowledgeGraphDao().nodeById(node.id)!!.id,
        )
        assertNotNull(db.knowledgeGraphDao().nodeById(node.id)!!.forgottenAt)
        assertTrue("activation must not see it", db.knowledgeGraphDao().recentNodes(10).isEmpty())
        assertTrue("search must not see it", db.knowledgeGraphDao().search("garage", 10).isEmpty())

        val activation = KnowledgeGraph.activate(
            "what is the garage code",
            db.knowledgeGraphDao().recentNodes(10).map {
                KnowledgeGraph.Node(it.id, it.kind, it.topic, it.content, it.salience, it.accessCount)
            },
            emptyList(),
        )
        assertTrue(activation.nodes.isEmpty())
    }

    @Test
    fun `an unrelated memory is not touched`() = runBlocking {
        seed("wifi", "The wifi password is hunter2.", id = "wifi")
        seed("deployment-key", "The deployment key is old.keystore.", id = "key")

        learner.ingestUserMessage("Forget that the wifi password is hunter2")

        assertNull(db.knowledgeDao().get("key")!!.forgottenAt)
        val out = recall("deployment key")
        assertTrue(out, out.contains("old.keystore"))
    }

    @Test
    fun `an ambiguous forget retires nothing`() = runBlocking {
        seed("office", "The office password is alpha.", id = "a")
        seed("office", "The office password is beta.", id = "b")

        val retired = learner.ingestUserMessage("Forget the office password")

        assertTrue(retired.isEmpty())
        assertNull(db.knowledgeDao().get("a")!!.forgottenAt)
        assertNull(db.knowledgeDao().get("b")!!.forgottenAt)
    }

    @Test
    fun `a forget that resolves nothing writes nothing`() = runBlocking {
        seed("wifi", "The wifi password is hunter2.")
        assertTrue(learner.ingestUserMessage("Forget the office laser printer").isEmpty())
        assertEquals(0, db.knowledgeGraphDao().nodeCount())
        assertNull(db.knowledgeDao().get("k-1")!!.forgottenAt)
    }

    @Test
    fun `a forget sentence is never mined as a preference or fact`() = runBlocking {
        assertTrue(learner.ingestUserMessage("Forget that I prefer dark mode").isEmpty())
        assertTrue(db.knowledgeGraphDao().countsByKind().isEmpty())
        assertEquals(0, db.knowledgeDao().count())
    }
}
