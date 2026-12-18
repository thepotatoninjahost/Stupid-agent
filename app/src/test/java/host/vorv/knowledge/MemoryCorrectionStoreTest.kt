package host.vorv.knowledge

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonObject
import host.vorv.data.VorvDatabase
import host.vorv.data.entity.KnowledgeEntry
import host.vorv.tools.MemoryRecallTool
import host.vorv.tools.MemoryWriteTool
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
 * Runs the real Room store and the real tools: a correction must supersede its
 * predecessor, the predecessor must survive for history, and active recall
 * must stop returning it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class MemoryCorrectionStoreTest {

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

    private fun recall(query: String) = runBlocking {
        MemoryRecallTool(db).run(
            JsonObject().apply {
                addProperty("query", query)
                addProperty("limit", 5)
            },
            ctx,
        )
    }

    private suspend fun seedOld(): String {
        val id = "old-key"
        db.knowledgeDao().upsert(
            KnowledgeEntry(
                id = id,
                ts = System.currentTimeMillis() - 10_000,
                topic = "deployment-key",
                content = "The deployment key is old.keystore.",
                source = "user-taught",
                citationType = "memory",
                confidence = 0.9f,
            ),
        )
        return id
    }

    @Test
    fun `a correction supersedes its predecessor and recall stops returning it`() = runBlocking {
        val oldId = seedOld()
        val written = learner.ingestUserMessage("No — the deployment key moved to new.keystore")
        assertEquals(1, written.size)

        val correction = db.knowledgeDao().get(written.single())
        assertNotNull(correction)
        assertEquals("user-correction", correction!!.source)
        assertEquals("The deployment key is new.keystore.", correction.content)
        assertEquals("0.95 confidence", 0.95f, correction.confidence, 0.0001f)
        assertEquals("must name its predecessor", oldId, correction.supersedesId)

        // History is preserved, not deleted.
        assertEquals("The deployment key is old.keystore.", db.knowledgeDao().get(oldId)!!.content)

        // The active query excludes the replaced row; the answer is the new value.
        val active = db.knowledgeDao().searchFtsActive("\"deployment\"*", 10)
        assertTrue(active.none { it.id == oldId })
        assertTrue(active.any { it.id == correction.id })

        val r = recall("deployment key")
        assertTrue(r.output, r.output.contains("new.keystore"))
        assertTrue("the replaced value must not answer recall", !r.output.contains("old.keystore"))
    }

    @Test
    fun `a second correction replaces the first, not the original`() = runBlocking {
        seedOld()
        val firstId = learner.ingestUserMessage("No, the deployment key moved to new.keystore").single()
        val secondId = learner.ingestUserMessage("Actually, the deployment key is final.keystore").single()

        assertEquals(firstId, db.knowledgeDao().get(secondId)!!.supersedesId)
        val r = recall("deployment key")
        assertTrue(r.output, r.output.contains("final.keystore"))
        assertTrue(!r.output.contains("new.keystore"))
        assertTrue(!r.output.contains("old.keystore"))
    }

    @Test
    fun `a correction with no matching memory does not supersede anything`() = runBlocking {
        seedOld()
        val id = learner.ingestUserMessage("Actually, the office wifi password is hunter2").single()
        assertNull(db.knowledgeDao().get(id)!!.supersedesId)
        assertEquals("the unrelated memory is still active", "old-key", db.knowledgeDao().searchLikeActive("deployment", 5).single().id)
    }

    @Test
    fun `memory_write supersedes the row it names`() = runBlocking {
        val oldId = seedOld()
        val r = MemoryWriteTool(db).run(
            JsonObject().apply {
                addProperty("topic", "deployment-key")
                addProperty("content", "The deployment key is manual.keystore.")
                addProperty("supersedes", oldId)
            },
            ctx,
        )
        assertTrue(r.output, r.ok)
        val active = db.knowledgeDao().searchFtsActive("\"deployment\"*", 10)
        assertEquals(listOf("manual.keystore"), active.map { it.content.substringAfter("is ").trimEnd('.') })
    }

    @Test
    fun `the exact kayak case - a question after an opener never becomes a memory`() = runBlocking {
        val w = MemoryWriteTool(db).run(
            JsonObject().apply {
                addProperty("topic", "kayak")
                addProperty("content", "my kayak is kept in the boathouse.")
            },
            ctx,
        )
        assertTrue(w.output, w.ok)

        // A pointed follow-up question must not write a "correction" note.
        val written = learner.ingestUserMessage("No, where is my kayak stored?")
        assertEquals(emptyList<String>(), written)
        assertEquals(1, db.knowledgeDao().count())

        val r = recall("where is my kayak stored")
        assertTrue(r.output, r.output.contains("my kayak is kept in the boathouse."))
        assertTrue(r.output, r.output.contains("boathouse"))
        assertTrue("a question must not be a memory: ${r.output}", !r.output.contains("kayak-stored"))
        val firstHit = r.output.lines().firstOrNull { it.startsWith("[id=") }.orEmpty()
        assertTrue("the real note must be the top hit: ${r.output}", firstHit.startsWith("[id=" + w.citation!!.ref.take(8)))
    }

    @Test
    fun `an already stored question is never recalled as a fact`() = runBlocking {
        val w = MemoryWriteTool(db).run(
            JsonObject().apply {
                addProperty("topic", "kayak")
                addProperty("content", "my kayak is kept in the boathouse.")
            },
            ctx,
        )
        assertTrue(w.output, w.ok)
        // The fake row an older build already wrote on the phone.
        db.knowledgeDao().upsert(
            KnowledgeEntry(
                id = "fake-question",
                ts = System.currentTimeMillis() + 1_000,
                topic = "kayak-stored",
                content = "Where is my kayak stored?.",
                source = "user-correction",
                citationType = "memory",
                confidence = 0.95f,
            ),
        )
        val r = recall("where is my kayak stored")
        assertTrue(r.output, r.output.contains("my kayak is kept in the boathouse."))
        assertTrue("a stored question is not an answer: ${r.output}", !r.output.contains("kayak-stored"))
        assertTrue("a topic label must not prefix the memory: ${r.output}", !r.output.contains("kayak:"))
        val firstHit = r.output.lines().firstOrNull { it.startsWith("[id=") }.orEmpty()
        assertTrue("the real note must be the top hit: ${r.output}", firstHit.startsWith("[id=" + w.citation!!.ref.take(8)))
        assertTrue(
            "the hit must be the plain sentence: $firstHit",
            firstHit.endsWith("my kayak is kept in the boathouse."),
        )
        assertEquals(
            "the citation must point to the real fact, never the stored question",
            w.citation!!.ref,
            r.citation?.ref,
        )
    }

    @Test
    fun `a stored question with no real fact is never cited`() = runBlocking {
        db.knowledgeDao().upsert(
            KnowledgeEntry(
                id = "only-question",
                ts = System.currentTimeMillis(),
                topic = "kayak-stored",
                content = "Where is my kayak stored?.",
                source = "user-correction",
                citationType = "memory",
                confidence = 0.95f,
            ),
        )
        val r = recall("where is my kayak stored")
        assertTrue(r.ok)
        assertTrue("the question must not be printed: ${r.output}", !r.output.contains("Where is my kayak"))
        assertNull("a stored question must never get the citation", r.citation)
    }

    @Test
    fun `recall prints a memory as a plain sentence, not topic colon content`() = runBlocking {
        seedOld()
        val r = recall("deployment key")
        assertTrue(r.output, r.output.contains("The deployment key is old.keystore."))
        assertTrue(
            "the topic label must not prefix the memory sentence: ${r.output}",
            !r.output.contains("deployment-key:"),
        )
    }

    @Test
    fun `memory_write mirrors the note into the knowledge web under the same id`() = runBlocking {
        val w = MemoryWriteTool(db).run(
            JsonObject().apply {
                addProperty("topic", "kayak")
                addProperty("content", "my kayak is kept in the boathouse.")
            },
            ctx,
        )
        assertTrue(w.output, w.ok)
        val node = db.knowledgeGraphDao().nodeById(w.citation!!.ref)
        assertNotNull("a taught fact must be visible to the chat prompt", node)
        assertEquals("fact", node!!.kind)
        assertEquals("my kayak is kept in the boathouse.", node.content)
        // Re-teaching the same fact does not stack a duplicate node.
        MemoryWriteTool(db).run(
            JsonObject().apply {
                addProperty("topic", "kayak")
                addProperty("content", "my kayak is kept in the boathouse.")
            },
            ctx,
        )
        assertEquals(1, db.knowledgeGraphDao().nodeCount())
    }

    @Test
    fun `an ordinary message is still learned and changes nothing`() = runBlocking {
        val oldId = seedOld()
        val written = learner.ingestUserMessage("Remember that the porch light timer is 7:15pm")
        assertEquals(1, written.size)
        assertNull(db.knowledgeDao().get(oldId)!!.supersedesId)
    }
}
