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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The owner's rule (docs/RULES.md): memory must be found by MEANING, not by
 * shared words. "Keyword matching is how things are lost or over looked."
 *
 * These tests pin the promise from the outside: a note saved as "the car" is
 * found from "my vehicle"; a note that shares no word with the question is
 * found from a related question; with no key the answer says it used word
 * matching and still returns the word match; and the setting off gives the old
 * behaviour.
 *
 * [ConceptMeaning] stands in for the cloud number lists: it treats car/vehicle
 * as one meaning and build/gradle/release as another, so a match can only come
 * from meaning, never from a shared word.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class MemoryMeaningRecallTest {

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

    private class ConceptMeaning(private val db: VorvDatabase) : MeaningRecall {
        var searches = 0
        var indexed = mutableListOf<KnowledgeEntry>()
        var failure: String? = null

        private fun concepts(text: String): Set<Int> {
            val words = text.lowercase().split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() }.toSet()
            val found = mutableSetOf<Int>()
            if (words.any { it in setOf("car", "vehicle", "auto", "drive", "driving") }) found += 1
            if (words.any { it in setOf("build", "gradle", "release", "compile", "variant") }) found += 2
            return found
        }

        override suspend fun index(entries: List<KnowledgeEntry>) {
            indexed += entries
        }

        override suspend fun search(query: String, limit: Int): List<Pair<KnowledgeEntry, Float>> {
            searches++
            failure?.let { throw MeaningUnavailable(it) }
            val wanted = concepts(query)
            if (wanted.isEmpty()) return emptyList()
            return db.knowledgeDao().activeRecent(500)
                .mapNotNull { entry ->
                    val shared = concepts(entry.topic + " " + entry.content).intersect(wanted)
                    if (shared.isEmpty()) null else entry to 0.9f
                }
                .take(limit)
        }
    }

    private fun note(topic: String, content: String) = runBlocking {
        db.knowledgeDao().upsert(
            KnowledgeEntry(
                topic = topic,
                content = content,
                source = "memory_write",
                citationType = "memory",
            ),
        )
    }

    private fun recall(query: String, meaning: MeaningRecall?, enabled: Boolean = true): String =
        runBlocking {
            MemoryRecallTool(
                db,
                meaning = meaning,
                meaningEnabled = { enabled },
            ).run(
                JsonObject().apply {
                    addProperty("query", query)
                    addProperty("limit", 5)
                },
                ctx,
            ).output
        }

    @Test
    fun `a note saved as the car is found from the question my vehicle`() {
        note("car", "The car is a blue estate parked in the garage.")
        val out = recall("my vehicle", ConceptMeaning(db))
        assertTrue("the car note must answer a question about a vehicle:\n$out", out.contains("blue estate"))
    }

    @Test
    fun `a note with no shared words is found from a related question`() {
        // Not one word in common with the question — not even a stop word.
        note("packaging", "Gradle fails on release variant when minify runs.")
        val out = recall("Fix a broken build", ConceptMeaning(db))
        assertTrue("the packaging note must answer a build question:\n$out", out.contains("Gradle fails"))
    }

    @Test
    fun `with no key it says it used word matching and still returns the word match`() {
        note("car", "The car is red and needs new tyres.")
        val out = recall("red car", meaning = null, enabled = true)
        assertTrue("the word match must still be returned:\n$out", out.contains("needs new tyres"))
        val line = out.lines().firstOrNull { it.startsWith("(word matching:") }
        assertTrue("one plain line must say words were used:\n$out", line != null)
        assertTrue("the line must be one line, not a report", line!!.length < 200)
    }

    @Test
    fun `off in settings gives the old behaviour`() {
        note("car", "The car is a blue estate parked in the garage.")
        val out = recall("my vehicle", ConceptMeaning(db), enabled = false)
        assertFalse("a meaning-only match must not happen when the setting is off:\n$out", out.contains("blue estate"))
        assertFalse("and it must not claim word matching was a fallback", out.contains("(word matching:"))
    }

    @Test
    fun `an unavailable cloud search falls back to words and says so`() {
        note("car", "The car is a blue estate parked in the garage.")
        val meaning = ConceptMeaning(db).apply { failure = "no network" }
        val out = recall("blue estate", meaning)
        assertTrue("words must still find the note:\n$out", out.contains("blue estate"))
        assertTrue("the answer must say it used words:\n$out", out.contains("(word matching:"))
    }

    @Test
    fun `a new note is added to the meaning index when it is written`() {
        val meaning = ConceptMeaning(db)
        runBlocking {
            MemoryWriteTool(db, meaning).run(
                JsonObject().apply {
                    addProperty("topic", "car")
                    addProperty("content", "The car is a blue estate parked in the garage.")
                },
                ctx,
            )
        }
        assertTrue(
            "the note must be indexed as it is written, not on the next lookup",
            meaning.indexed.any { it.content.contains("blue estate") },
        )
    }
}
