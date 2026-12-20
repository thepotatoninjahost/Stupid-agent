package host.vorv.tools

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonObject
import host.vorv.data.VorvDatabase
import host.vorv.data.entity.KnowledgeEdgeEntity
import host.vorv.data.entity.KnowledgeEntry
import host.vorv.data.entity.KnowledgeNodeEntity
import host.vorv.knowledge.Embedder
import host.vorv.knowledge.KnowledgeGraph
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
 * ORDER 6 / docs/RULES.md memory correction: memory recall and the knowledge
 * web find by THREE things, not meaning alone:
 *
 *  1. meaning (pinned by the existing meaning tests);
 *  2. a certain word or phrase when the operator asks for one;
 *  3. relation: notes near in meaning, notes related through another note,
 *     and notes that share no words still found as related.
 *
 * This test reaches the new optional web service by reflection so it compiles
 * and FAILS on the old tree, where word matching is only AND-prefix FTS and no
 * relation expansion exists.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MemoryRule6Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var db: VorvDatabase
    private val ctx = ToolContext(taskId = "t", iteration = 1, workspaceUri = null, confirm = null)
    private val embedder = FoodEmbedder()

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, VorvDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() = db.close()

    /** Two meaning axes: cooking and vehicles. Query "dinner" is cooking. */
    private class FoodEmbedder : Embedder {
        override suspend fun model() = "rule6-fake-1"

        override suspend fun embed(texts: List<String>, query: Boolean): List<FloatArray> =
            texts.map { text ->
                val words = text.lowercase().split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() }.toSet()
                val food = if (words.any {
                        it in setOf(
                            "dinner", "making", "kitchen", "chef", "cook", "stirred",
                            "simmered", "arborio", "rice", "saffron", "parmesan",
                            "creamy", "grain", "dish", "cheddar", "herbs",
                        )
                    }) 1f else 0f
                val vehicle = if (words.any { it in setOf("car", "vehicle", "van", "drive") }) 1f else 0f
                floatArrayOf(food, vehicle, 0.01f)
            }
    }

    private fun webMeaningOrNull(): Any? {
        val cls = try {
            Class.forName("host.vorv.knowledge.KnowledgeWebMeaning")
        } catch (_: ClassNotFoundException) {
            return null
        }
        val ctor = cls.constructors.firstOrNull { c ->
            c.parameterCount == 2 &&
                c.parameterTypes[0] == VorvDatabase::class.java &&
                c.parameterTypes[1].isInstance(embedder)
        } ?: return null
        return ctor.newInstance(db, embedder)
    }

    /** Old tree has only the one-argument MemoryWebTool; new tree has optional meaning. */
    private fun webTool(meaning: Any?): Tool {
        val cls = MemoryWebTool::class.java
        val two = cls.constructors.firstOrNull { c ->
            c.parameterCount == 2 && c.parameterTypes[1].name.endsWith("KnowledgeWebMeaning")
        }
        return if (two != null) {
            two.newInstance(db.knowledgeGraphDao(), meaning) as Tool
        } else {
            cls.constructors.first { it.parameterCount == 1 }
                .newInstance(db.knowledgeGraphDao()) as Tool
        }
    }

    private suspend fun note(id: String, topic: String, content: String) {
        db.knowledgeDao().upsert(
            KnowledgeEntry(
                id = id,
                topic = topic,
                content = content,
                source = "memory_write",
                citationType = "memory",
            ),
        )
    }

    private suspend fun recall(
        tool: MemoryRecallTool,
        query: String,
        limit: Int = 5,
        match: String? = null,
    ): ToolResult = tool.run(
        JsonObject().apply {
            addProperty("query", query)
            addProperty("limit", limit)
            match?.let { addProperty("match", it) }
        },
        ctx,
    )

    // ------------------------------------------------------------ relation: near

    @Test
    fun `memory_recall finds a no-shared-word note near a hit in meaning`() = runBlocking {
        note("r6-risotto", "risotto", "The chef stirred arborio rice with saffron and parmesan.")
        note("r6-recipe", "recipe", "The cook simmered a creamy grain dish with cheddar and herbs.")
        val a = KnowledgeGraph.tokenize("The chef stirred arborio rice with saffron and parmesan.").toSet()
        val b = KnowledgeGraph.tokenize("The cook simmered a creamy grain dish with cheddar and herbs.").toSet()
        assertEquals("the pair must share no word for this test to mean anything", emptySet<String>(), a.intersect(b))

        val tool = MemoryRecallTool(db, MemoryMeaningIndex(db, embedder), { true })
        val r = recall(tool, "making dinner in the kitchen", limit = 1)

        assertTrue(r.ok)
        assertTrue("the direct meaning hit must be shown:\n${r.output}", r.output.contains("meaning "))
        assertTrue("the near note must be shown:\n${r.output}", r.output.contains("saffron") || r.output.contains("parmesan") || r.output.contains("risotto"))
        assertTrue("the second no-shared-word note must be found by relation:\n${r.output}", r.output.contains("cheddar") || r.output.contains("simmered") || r.output.contains("recipe"))
        assertTrue("the relation must say it is near in meaning:\n${r.output}", r.output.contains("near in meaning"))
    }

    // --------------------------------------------------------- relation: through

    @Test
    fun `memory_recall finds a note related through another note`() = runBlocking {
        note("r6-porch-seed", "porch", "The porch light timer is set to 7:15pm.")
        note("r6-mid-evening", "evening", "Wind-down starts when the lamps are dimmed.")
        note("r6-far-bedtime", "bedtime", "The bedtime alarm plays at ten.")
        val graph = db.knowledgeGraphDao()
        graph.upsertEdge(
            KnowledgeEdgeEntity(
                fromId = "r6-porch-seed",
                toId = "r6-mid-evening",
                relation = "related",
                weight = 0.7f,
            ),
        )
        graph.upsertEdge(
            KnowledgeEdgeEntity(
                fromId = "r6-mid-evening",
                toId = "r6-far-bedtime",
                relation = "related",
                weight = 0.6f,
            ),
        )

        val tool = MemoryRecallTool(db, meaning = null, meaningEnabled = { false })
        val r = recall(tool, "porch")

        assertTrue(r.ok)
        assertTrue("the direct hit must be present:\n${r.output}", r.output.contains("7:15pm"))
        assertTrue(
            "a note two links away must be found through the middle note:\n${r.output}",
            r.output.contains("bedtime alarm"),
        )
        assertTrue(
            "the relation must name the note it went through:\n${r.output}",
            r.output.contains("related through") && r.output.contains("r6-mid-e"),
        )
    }

    // ------------------------------------------------------- explicit word/phrase

    @Test
    fun `memory_recall match words returns the literal phrase in order`() = runBlocking {
        note("r6-phrase-hit", "porch", "The porch light timer is set to 7:15pm.")
        note("r6-phrase-miss", "reminder", "The timer is set for the porch light.")
        val tool = MemoryRecallTool(db, meaning = null, meaningEnabled = { false })
        val r = recall(tool, "porch light timer", match = "words")

        assertTrue(r.ok)
        assertTrue("the literal phrase must be found:\n${r.output}", r.output.contains("7:15pm"))
        assertTrue(
            "words in another order must not match the requested phrase:\n${r.output}",
            !r.output.contains("for the porch light"),
        )
        assertTrue("the answer must say it was a word/phrase match:\n${r.output}", r.output.contains("word/phrase"))
    }

    @Test
    fun `memory_recall match words returns the whole word not a longer word`() = runBlocking {
        note("r6-word-hit", "animal", "The cat sleeps on the warm laptop.")
        note("r6-word-miss", "label", "The category label is on the box.")
        val tool = MemoryRecallTool(db, meaning = null, meaningEnabled = { false })
        val r = recall(tool, "cat", match = "words")

        assertTrue(r.ok)
        assertTrue("the whole word must be found:\n${r.output}", r.output.contains("cat sleeps"))
        assertTrue(
            "a longer word that merely starts with 'cat' must not be returned:\n${r.output}",
            !r.output.contains("category"),
        )
        assertTrue("the answer must say it was a word/phrase match:\n${r.output}", r.output.contains("word/phrase"))
    }

    // ------------------------------------------------------ knowledge web: words

    @Test
    fun `memory_web query match words returns the literal word and phrase only`() = runBlocking {
        val dao = db.knowledgeGraphDao()
        dao.upsertNode(
            KnowledgeNodeEntity(id = "r6-web-cat", kind = "fact", topic = "animal", content = "The cat sleeps on the warm laptop.", source = "memory_write", salience = 0.9f),
        )
        dao.upsertNode(
            KnowledgeNodeEntity(id = "r6-web-category", kind = "fact", topic = "label", content = "The category label is on the box.", source = "memory_write", salience = 0.9f),
        )
        dao.upsertNode(
            KnowledgeNodeEntity(id = "r6-web-phrase", kind = "fact", topic = "porch", content = "The porch light timer is set to 7:15pm.", source = "memory_write", salience = 0.9f),
        )
        dao.upsertNode(
            KnowledgeNodeEntity(id = "r6-web-order", kind = "fact", topic = "reminder", content = "The timer is set for the porch light.", source = "memory_write", salience = 0.9f),
        )
        val tool = webTool(null)

        val word = tool.run(
            JsonObject().apply {
                addProperty("action", "query")
                addProperty("q", "cat")
                addProperty("match", "words")
            },
            ctx,
        )
        assertTrue(word.ok)
        assertTrue("the whole word must be found:\n${word.output}", word.output.contains("cat sleeps"))
        assertTrue("a longer word starting with cat must not be returned:\n${word.output}", !word.output.contains("category"))
        assertTrue("the output must name word/phrase matching:\n${word.output}", word.output.contains("word/phrase"))

        val phrase = tool.run(
            JsonObject().apply {
                addProperty("action", "query")
                addProperty("q", "porch light timer")
                addProperty("match", "words")
            },
            ctx,
        )
        assertTrue(phrase.ok)
        assertTrue("the literal phrase must be found:\n${phrase.output}", phrase.output.contains("7:15pm"))
        assertTrue("words in another order must not match:\n${phrase.output}", !phrase.output.contains("for the porch light"))
        assertTrue("the output must name word/phrase matching:\n${phrase.output}", phrase.output.contains("word/phrase"))
    }

    // ----------------------------------------------- knowledge web: through notes

    @Test
    fun `memory_web query shows a note related through another note`() = runBlocking {
        val dao = db.knowledgeGraphDao()
        dao.upsertNode(
            KnowledgeNodeEntity(id = "r6-web-seed-note", kind = "fact", topic = "porch", content = "The porch light timer is set to 7:15pm.", source = "memory_write", salience = 0.9f),
        )
        dao.upsertNode(
            KnowledgeNodeEntity(id = "r6-web-mid-note", kind = "fact", topic = "evening", content = "Wind-down starts when the lamps are dimmed.", source = "memory_write", salience = 0.8f),
        )
        dao.upsertNode(
            KnowledgeNodeEntity(id = "r6-web-far-note", kind = "fact", topic = "bedtime", content = "The bedtime alarm plays at ten.", source = "memory_write", salience = 0.7f),
        )
        dao.upsertEdge(KnowledgeEdgeEntity(fromId = "r6-web-seed-note", toId = "r6-web-mid-note", relation = "related", weight = 0.7f))
        dao.upsertEdge(KnowledgeEdgeEntity(fromId = "r6-web-mid-note", toId = "r6-web-far-note", relation = "related", weight = 0.6f))
        val tool = webTool(null)

        val r = tool.run(
            JsonObject().apply {
                addProperty("action", "query")
                addProperty("q", "porch")
            },
            ctx,
        )
        assertTrue(r.ok)
        assertTrue("the direct hit must be present:\n${r.output}", r.output.contains("7:15pm"))
        assertTrue(
            "a note two links away must be shown as related through the middle note:\n${r.output}",
            r.output.contains("bedtime"),
        )
        assertTrue(
            "the output must name the middle note in the path:\n${r.output}",
            r.output.contains("through") && r.output.contains("r6-web-m"),
        )
    }
}
