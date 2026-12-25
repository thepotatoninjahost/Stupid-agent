package host.vorv.knowledge

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonObject
import host.vorv.data.VorvDatabase
import host.vorv.data.entity.KnowledgeEntry
import host.vorv.data.entity.KnowledgeNodeEntity
import host.vorv.kernel.KnowledgePrompt
import host.vorv.tools.MemoryRecallTool
import host.vorv.tools.ToolContext
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 0.9.60 — the upgrade repair. Runs the real Room store: an older build left a
 * stored question row and correction node above the real fact, lesson nodes
 * quoting every question, and a flat fact that never reached the knowledge web.
 * The repair must retire only stored questions, keep real facts, keep lesson
 * nodes active, mirror the missing fact, and stay idempotent.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class KnowledgeWebRepairTest {

    private lateinit var db: VorvDatabase
    private val ctx = ToolContext(taskId = "t", iteration = 1, workspaceUri = null, confirm = null)
    private val t0 = 1_700_000_000_000L

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, VorvDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() = db.close()

    private suspend fun seedOldFact(
        id: String = "fact-old",
        topic: String = "kayak",
        content: String = "my kayak is kept in the boathouse.",
    ) {
        db.knowledgeDao().upsert(
            KnowledgeEntry(
                id = id,
                ts = t0 - 5_000,
                topic = topic,
                content = content,
                source = "memory_write",
                citationType = "memory",
                citationRef = id,
                confidence = 0.9f,
            ),
        )
    }

    private suspend fun seedStoredQuestion(
        rowId: String = "fake-question-row",
        nodeId: String = "fake-question-node",
        topic: String = "kayak-stored",
        content: String = "Where is my kayak stored?.",
    ) {
        db.knowledgeDao().upsert(
            KnowledgeEntry(
                id = rowId,
                ts = t0,
                topic = topic,
                content = content,
                source = "user-correction",
                citationType = "memory",
                citationRef = rowId,
                confidence = 0.95f,
            ),
        )
        db.knowledgeGraphDao().upsertNode(
            KnowledgeNodeEntity(
                id = nodeId,
                ts = t0 - 1_000,
                kind = "correction",
                topic = topic,
                content = content,
                source = "user-correction",
                salience = 0.95f,
            ),
        )
    }

    private suspend fun seedLesson(id: String = "lesson-old") {
        db.knowledgeGraphDao().upsertNode(
            KnowledgeNodeEntity(
                id = id,
                ts = t0 - 4_000,
                kind = "lesson",
                topic = "kayak-stored",
                content = "Task \"No, where is my kayak stored?\" completed after 1 iteration(s), tools: no tools.",
                source = "task-outcome",
                salience = 0.45f,
            ),
        )
    }

    @Test
    fun `upgrade retires the stored question backfills the fact and fixes the prompt and recall`() = runBlocking {
        seedOldFact()
        seedStoredQuestion()
        seedLesson()
        val kd = db.knowledgeDao()
        val gd = db.knowledgeGraphDao()

        val report = KnowledgeWebRepair.run(db, t0 + 1_000)

        // Real fact survives and gains a mirror node under the SAME id.
        assertNotNull("a real fact must never be deleted", kd.getActive("fact-old"))
        val factNode = gd.nodeById("fact-old")
        assertNotNull("the missing fact must be mirrored into the web", factNode)
        assertEquals("fact", factNode!!.kind)
        assertEquals("my kayak is kept in the boathouse.", factNode.content)
        assertNull("the mirrored fact must be active", factNode.forgottenAt)
        assertEquals("the mirror keeps the row id so a citation resolves", "fact-old", factNode.citationRef)
        assertEquals(1, report.mirroredFacts)

        // Stored question is retired (kept for audit), never deleted.
        val questionRow = kd.get("fake-question-row")
        assertNotNull("a retired question stays for audit", questionRow)
        assertNotNull("the question row must be forgotten", questionRow!!.forgottenAt)
        assertNotNull("the question correction node must be forgotten", gd.nodeById("fake-question-node")!!.forgottenAt)

        // Lesson node is NOT retired: task outcomes are still saved as lessons.
        val lesson = gd.nodeById("lesson-old")!!
        assertNull("a lesson node must stay active and not be forgotten", lesson.forgottenAt)
        assertTrue("the lesson node must still be in the active web", gd.activeNodes().any { it.id == "lesson-old" })

        // The prompt shows only the real fact: active lessons stay out of the
        // prompt, which is a prompt-side filter only.
        val nodes = gd.activeNodes().map {
            KnowledgeGraph.Node(it.id, it.kind, it.topic, it.content, it.salience, it.accessCount)
        }
        val act = KnowledgeGraph.activate("where is my kayak stored", nodes, emptyList())
        val prompt = KnowledgePrompt.section(act, null, false)
        assertTrue("the real fact must be in the prompt: $prompt", prompt.contains("my kayak is kept in the boathouse."))
        assertFalse("no question text in the prompt: $prompt", prompt.contains("Where is my kayak"))
        assertFalse("no lesson text in the prompt: $prompt", prompt.contains("Task \""))
        assertFalse("no topic-label prefix in the prompt: $prompt", prompt.contains("kayak: my kayak"))
        assertFalse("no legacy question topic in the prompt: $prompt", prompt.contains("kayak-stored"))

        // memory_recall returns the real fact first and cites it, not the question.
        val recall = MemoryRecallTool(db).run(
            JsonObject().apply {
                addProperty("query", "where is my kayak stored")
                addProperty("limit", 5)
            },
            ctx,
        )
        assertTrue(recall.error ?: "", recall.ok)
        assertTrue(recall.output, recall.output.contains("my kayak is kept in the boathouse."))
        assertFalse("the question must never be printed: ${recall.output}", recall.output.contains("Where is my kayak stored"))
        assertFalse("the question topic must never be printed: ${recall.output}", recall.output.contains("kayak-stored"))
        val firstHit = recall.output.lines().firstOrNull { it.startsWith("[id=") }.orEmpty()
        assertTrue("the real fact must be the first hit: ${recall.output}", firstHit.startsWith("[id=fact-old"))
        assertTrue("the hit must be a plain sentence: $firstHit", firstHit.endsWith("my kayak is kept in the boathouse."))
        assertEquals("the citation must be the real fact", "fact-old", recall.citation?.ref)
    }

    @Test
    fun `repair is general for another fact and another question`() = runBlocking {
        seedOldFact(
            id = "passport-fact",
            topic = "passport",
            content = "My passport is in the blue drawer.",
        )
        seedStoredQuestion(
            rowId = "passport-question-row",
            nodeId = "passport-question-node",
            topic = "passport-kept",
            content = "Where is my passport kept?.",
        )

        KnowledgeWebRepair.run(db, t0 + 2_000)

        val nodes = db.knowledgeGraphDao().activeNodes().map {
            KnowledgeGraph.Node(it.id, it.kind, it.topic, it.content, it.salience, it.accessCount)
        }
        val prompt = KnowledgePrompt.section(
            KnowledgeGraph.activate("where is my passport kept", nodes, emptyList()),
            null,
            false,
        )
        assertTrue("the real passport fact must be in the prompt: $prompt", prompt.contains("My passport is in the blue drawer."))
        assertFalse("the passport question must not enter the prompt: $prompt", prompt.contains("Where is my passport"))
        assertFalse("no topic-label prefix in the prompt: $prompt", prompt.contains("passport: My passport"))

        val recall = MemoryRecallTool(db).run(
            JsonObject().apply { addProperty("query", "where is my passport kept") },
            ctx,
        )
        assertTrue(recall.error ?: "", recall.ok)
        val firstHit = recall.output.lines().firstOrNull { it.startsWith("[id=") }.orEmpty()
        assertTrue("the passport fact must be first: ${recall.output}", firstHit.startsWith("[id=${ "passport-fact".take(8) }"))
        assertTrue(recall.output, recall.output.contains("My passport is in the blue drawer."))
        assertEquals("passport-fact", recall.citation?.ref)
    }

    @Test
    fun `repair is idempotent keeps existing mirrors and does not resurrect a forgotten node`() = runBlocking {
        val gd = db.knowledgeGraphDao()
        // A fact that already has its mirror node: must be left untouched.
        seedOldFact(id = "fact-mirrored", topic = "kayak", content = "my kayak is kept in the boathouse.")
        gd.upsertNode(
            KnowledgeNodeEntity(
                id = "fact-mirrored",
                ts = t0 - 5_000,
                kind = "fact",
                topic = "kayak",
                content = "my kayak is kept in the boathouse.",
                source = "memory_write",
                citationRef = "fact-mirrored",
                salience = 0.4f,
                accessCount = 7,
                lastAccessedAt = t0 - 5_000,
            ),
        )
        // A fact row whose node was explicitly forgotten: must stay forgotten.
        seedOldFact(id = "fact-forgotten", topic = "bike", content = "My bike is in the garage.")
        gd.upsertNode(
            KnowledgeNodeEntity(
                id = "fact-forgotten",
                ts = t0 - 5_000,
                kind = "fact",
                topic = "bike",
                content = "My bike is in the garage.",
                source = "memory_write",
                citationRef = "fact-forgotten",
                salience = 0.9f,
                forgottenAt = t0 - 100,
            ),
        )
        // A fact with a different node id but the same content: no duplicate.
        seedOldFact(id = "fact-content-only", topic = "tent", content = "The tent is in the attic.")
        gd.upsertNode(
            KnowledgeNodeEntity(
                id = "existing-tent-node",
                ts = t0 - 5_000,
                kind = "fact",
                topic = "tent",
                content = "The tent is in the attic.",
                source = "chat-learned",
                salience = 0.9f,
            ),
        )
        val before = gd.nodeCount()

        val first = KnowledgeWebRepair.run(db, t0 + 3_000)
        val second = KnowledgeWebRepair.run(db, t0 + 4_000)

        assertEquals("no new node is needed for already-mirrored or duplicate facts", 0, first.mirroredFacts)
        assertEquals("a second run writes nothing", 0, second.mirroredFacts)
        assertEquals(before, gd.nodeCount())
        val mirrored = gd.nodeById("fact-mirrored")!!
        assertEquals("an existing mirror is not overwritten", 7, mirrored.accessCount)
        assertEquals(0.4f, mirrored.salience, 0.0001f)
        assertNotNull("a forgotten node must stay forgotten", gd.nodeById("fact-forgotten")!!.forgottenAt)
        assertNull("the duplicate fact did not add a second node under its row id", gd.nodeById("fact-content-only"))
        assertNotNull("the real fact rows are kept", db.knowledgeDao().getActive("fact-content-only"))
    }
}
