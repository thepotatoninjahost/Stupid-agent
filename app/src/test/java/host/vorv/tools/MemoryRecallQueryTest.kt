package host.vorv.tools

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonObject
import host.vorv.data.VorvDatabase
import host.vorv.data.entity.KnowledgeEntry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * #14 (code review, 2026-11-20): memory_recall passed the raw user string into
 * `knowledge_fts MATCH "$query*"`. Everything FTS4 treats as syntax — a quote, a
 * colon, a minus, a bare `*`, the words OR/NOT/NEAR — either threw
 * SQLiteException (silently downgraded to a different LIKE search) or changed
 * the query's meaning. These tests run the REAL Room FTS4 table, so the syntax
 * is SQLite's, not a mock's.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class MemoryRecallQueryTest {

    private lateinit var db: VorvDatabase
    private lateinit var tool: MemoryRecallTool
    private val ctx = ToolContext(taskId = "t", iteration = 1, workspaceUri = null, confirm = null)

    // A-79: a truncated preview promises the full text "by id"; memory_recall
    // did not accept an id, so that promise had no route.
    @Test
    fun `an id returns the full memory without searching`() = runBlocking {
        val long = "the complete text ".repeat(30)
        db.knowledgeDao().upsert(
            KnowledgeEntry(
                id = "id-long", topic = "long", content = long,
                source = "user-taught", citationType = "memory",
            ),
        )
        val r = tool.run(JsonObject().apply { addProperty("id", "id-long") }, ctx)
        assertTrue(r.error, r.ok)
        assertTrue("the whole content must be present, not a preview", r.output.contains(long))
    }

    @Test
    fun `the 8-char id printed by recall fetches the full memory`() = runBlocking {
        // 0.9.54 real-screen: recall output showed [id=first8 ...], but passing
        // that displayed id back failed with "No memory with id ... is active".
        val shown = "id-porch-light".take(8)
        val r = tool.run(JsonObject().apply { addProperty("id", shown) }, ctx)
        assertTrue(r.error, r.ok)
        assertTrue(r.output, r.output.contains("porch light is controlled"))
        assertTrue("the full id must be named: ${r.output}", r.output.contains("[id=id-porch-light]"))
    }

    @Test
    fun `an ambiguous short id is refused instead of guessing`() = runBlocking {
        runBlocking {
            for (id in listOf("abcdefgh-1", "abcdefgh-2")) {
                db.knowledgeDao().upsert(
                    KnowledgeEntry(
                        id = id, topic = id, content = "Memory $id",
                        source = "memory_write", citationType = "memory",
                    ),
                )
            }
        }
        val r = tool.run(JsonObject().apply { addProperty("id", "abcdefgh") }, ctx)
        assertFalse(r.ok)
        assertTrue(r.error!!, r.error!!.contains("ambiguous", ignoreCase = true))
    }

    @Test
    fun `an unknown id is an honest miss`() = runBlocking {
        val r = tool.run(JsonObject().apply { addProperty("id", "id-missing") }, ctx)
        assertFalse(r.ok)
        assertTrue(r.error!!.contains("No memory with id"))
    }

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, VorvDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        tool = MemoryRecallTool(db)
        runBlocking {
            db.knowledgeDao().upsert(
                KnowledgeEntry(
                    id = "id-porch-light",
                    topic = "porch-light",
                    content = "The porch light is controlled by the switch by the front door.",
                    source = "user-taught",
                    citationType = "memory",
                ),
            )
        }
    }

    @After
    fun tearDown() = db.close()

    private fun recall(query: String, limit: Int = 5) = runBlocking {
        tool.run(
            JsonObject().apply {
                addProperty("query", query)
                addProperty("limit", limit)
            },
            ctx,
        )
    }

    @Test
    fun `a real word still finds the memory`() {
        val r = recall("porch")
        assertTrue(r.ok)
        assertTrue(r.output, r.output.contains("porch light is controlled"))
    }

    @Test
    fun `who owns the key follows containment to the owner`() {
        runBlocking {
            for ((id, content) in listOf(
                "ownership" to "Alice owns the bag.",
                "contents" to "The bag contains the key.",
            )) {
                db.knowledgeDao().upsert(
                    KnowledgeEntry(
                        id = id,
                        topic = id,
                        content = content,
                        source = "memory_write",
                        citationType = "memory",
                    ),
                )
            }
        }
        val r = recall("who owns the key")
        assertTrue(r.ok)
        assertTrue(r.output, r.output.contains("Chain conclusion: Alice owns the key."))
        assertTrue(r.output, r.output.contains("Alice owns the bag."))
    }

    @Test
    fun `quote injection is a literal, not syntax`() {
        for (q in listOf("\"", "porch\" light", "\"\"\"\"", "porch\" OR \"1\"=\"1")) {
            val r = recall(q)
            assertTrue("query <$q> crashed", r.ok)
        }
    }

    @Test
    fun `punctuation heavy queries are safe`() {
        for (q in listOf("C++", "a:b", "-porch", "*", "porch*", "(porch", "porch)", "NEAR/2(porch)", "^porch")) {
            val r = recall(q)
            assertTrue("query <$q> crashed", r.ok)
        }
    }

    @Test
    fun `operator words are quoted so they cannot change the query`() {
        // Unquoted, OR would make this match the second branch too; quoted, it is
        // an ordinary (absent) word and the AND keeps the result empty.
        val r = recall("porch OR light")
        assertTrue(r.ok)
        assertTrue(r.output, r.output.contains("No memories matched"))
    }

    @Test
    fun `nothing searchable left is empty, not an error`() {
        val r = recall("\"\" -- ** ..")
        assertTrue(r.ok)
        assertTrue(r.output, r.output.contains("No memories matched"))
    }

    @Test
    fun `a pasted paragraph is capped`() {
        val words = (1..200).joinToString(" ") { "w$it" }
        val r = recall(words)
        assertTrue(r.ok)
        assertEquals(8, ftsQuery(words)!!.split(" ").size)
    }

    @Test
    fun `no matches is still ok and names the query`() {
        val r = recall("nothing-like-this")
        assertTrue(r.ok)
        assertTrue(r.output, r.output.contains("nothing-like-this"))
    }

    @Test
    fun `ftsQuery makes every word a quoted literal with the prefix inside the quotes`() {
        assertEquals("\"porch*\" \"light*\"", ftsQuery("porch light"))
        assertEquals("\"C*\" \"plus*\"", ftsQuery("C++ plus"))
        assertNull(ftsQuery("?!?"))
        assertEquals("\"OR*\"", ftsQuery("OR"))
    }

    @Test
    fun `a prefix query reaches an inflected stored word`() {
        runBlocking {
            db.knowledgeDao().upsert(
                KnowledgeEntry(
                    id = "id-owns",
                    topic = "ownership",
                    content = "Alice owns the bag.",
                    source = "memory_write",
                    citationType = "memory",
                ),
            )
        }
        val r = recall("own bag")
        assertTrue(r.output, r.output.contains("Alice owns the bag."))
        // The strict path must have found it; the partial tier would also
        // return the row, but would label it, and that would hide the bug.
        assertFalse(r.output, r.output.contains("partial match"))
    }

    @Test
    fun `a partial-question match is marked and returns the premise`() {
        runBlocking {
            db.knowledgeDao().upsert(
                KnowledgeEntry(
                    id = "id-owns",
                    topic = "ownership",
                    content = "Alice owns the bag.",
                    source = "memory_write",
                    citationType = "memory",
                ),
            )
            db.knowledgeDao().upsert(
                KnowledgeEntry(
                    id = "id-contains",
                    topic = "contents",
                    content = "The bag contains the key.",
                    source = "memory_write",
                    citationType = "memory",
                ),
            )
        }
        val r = recall("who owns the key")
        assertTrue(r.output, r.output.contains("Alice owns the bag."))
        assertTrue(r.output, r.output.contains("partial match"))
    }

    @Test
    fun `a chain older than the newest 500 active rows is still walked`() {
        runBlocking {
            // The premises are the oldest rows in the store; everything after
            // them is unrelated. The previous walk read activeRecent(500), so
            // both premises fell outside the window and the chain vanished.
            db.knowledgeDao().upsert(
                KnowledgeEntry(
                    id = "chain-key-bag",
                    ts = 1_000L,
                    topic = "location",
                    content = "The key is in the bag.",
                    source = "memory_write",
                    citationType = "memory",
                ),
            )
            db.knowledgeDao().upsert(
                KnowledgeEntry(
                    id = "chain-bag-car",
                    ts = 1_001L,
                    topic = "location",
                    content = "The bag is in the car.",
                    source = "memory_write",
                    citationType = "memory",
                ),
            )
            repeat(520) { i ->
                db.knowledgeDao().upsert(
                    KnowledgeEntry(
                        id = "newer-$i",
                        ts = 10_000L + i,
                        topic = "garden-$i",
                        content = "Garden note $i.",
                        source = "memory_write",
                        citationType = "memory",
                    ),
                )
            }
        }
        val r = recall("where is the key")
        assertTrue(r.output, r.output.contains("The bag is in the car."))
        assertTrue(r.output, r.output.contains("Chained evidence"))
    }

    @Test
    fun `a damaged fts index costs the chain but not the recall`() {
        runBlocking {
            db.knowledgeDao().upsert(
                KnowledgeEntry(
                    id = "chain-key-bag",
                    ts = 1_000L,
                    topic = "location",
                    content = "The key is in the bag.",
                    source = "memory_write",
                    citationType = "memory",
                ),
            )
            db.knowledgeDao().upsert(
                KnowledgeEntry(
                    id = "chain-bag-car",
                    ts = 1_001L,
                    topic = "location",
                    content = "The bag is in the car.",
                    source = "memory_write",
                    citationType = "memory",
                ),
            )
            // Damage the index the way the FTS4 manual describes one becoming
            // inconsistent: its shadow tables are changed underneath it. The
            // content table keeps every row; the index's segment directory now
            // claims it holds no documents. sqlite.org/fts3.html §9.1 names
            // `%_segdir` as the directory, and §7.3 lists direct changes to
            // shadow tables as a cause of integrity-check failure.
            db.openHelper.writableDatabase.execSQL("DELETE FROM knowledge_fts_segdir")

            // The break is real: all three rows are present, and the index has
            // gone blind to a word it found before the damage.
            assertEquals(3, db.knowledgeDao().count())
            assertTrue(db.knowledgeDao().searchFts("porch", 5).isEmpty())
        }

        // A question one stored row answers is still answered. The strict
        // tier's FTS query returns nothing, so its LIKE fallback supplies the
        // row: the base table is the source of truth, not the index.
        val direct = recall("porch light")
        assertTrue(direct.ok)
        assertTrue(
            direct.output,
            direct.output.contains("The porch light is controlled by the switch by the front door."),
        )

        // A question only the chain answers is not. The removed per-hop LIKE
        // fallback is exactly what used to let the walk read around this
        // damage; the cost is this absent evidence and conclusion.
        val chained = recall("where is the key")
        assertTrue(chained.ok)
        assertFalse(chained.output, chained.output.contains("Chained evidence"))
        assertFalse(chained.output, chained.output.contains("Chain conclusion"))
        assertTrue(chained.output, chained.output.contains("No memories matched 'where is the key'."))
    }

    /**
     * #85: `limit` is model-supplied and used to go straight to the ranker, so
     * limit=100000 asked for the whole memory table. The clamp is the rule the
     * tool now applies, and it is pinned directly because the query tiers cap
     * their own candidate pool at 50 — the end-to-end path cannot currently ask
     * for more than this rule already allows.
     */
    @Test
    fun `the model-supplied recall limit is clamped to the tool ceiling`() {
        assertEquals(MAX_RECALL_RESULTS, recallLimit(100_000))
        assertEquals(MAX_RECALL_RESULTS, recallLimit(MAX_RECALL_RESULTS))
        assertEquals(5, recallLimit(null))
        assertEquals(1, recallLimit(0))
        assertEquals(1, recallLimit(-7))
        assertEquals(3, recallLimit(3))
    }

    @Test
    fun `ftsOrQuery asks the index for stemmed partial matches`() {
        assertEquals("\"own*\" OR \"key*\"", ftsOrQuery("who owns the key"))
        assertEquals("\"depend*\" OR \"chain*\"", ftsOrQuery("dependency chain"))
        // "old" is a stopword, so it is not a term of its own; the literal
        // identifier guard in MemoryLooseMatch still requires old.keystore.
        assertEquals("\"key*\" OR \"keystore*\"", ftsOrQuery("key old.keystore"))
        assertNull(ftsOrQuery("?!?"))
        assertNull(ftsOrQuery("the of it"))
    }
}
