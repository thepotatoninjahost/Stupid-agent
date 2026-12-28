package host.vorv.reason

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import host.vorv.data.VorvDatabase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Citation resolution (docs/PLAN-REASONING-CORE.md §7).
 *
 * A citation must point at the flat memory row a reader can open. Resolving it
 * must not walk the whole belief store: a proof can cite many evidence rows
 * and the store can hold many beliefs, so the lookup has to be an indexed read.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class ReasonCitationLookupTest {
    private lateinit var context: Context
    private lateinit var db: VorvDatabase
    private val dbName = "reason-citation-lookup-test.db"

    /** Counts the calls a store makes, so a scan cannot hide. */
    private class CountingStore(private val inner: BeliefStore) : BeliefStore {
        var allCalls = 0
        var evidenceLookups = 0
        var prefixLookups = 0
        var relationLookups = 0
        var subjectLookups = 0

        override fun get(key: String): Belief? = inner.get(key)
        override fun put(belief: Belief) = inner.put(belief)
        override fun all(): List<Belief> {
            allCalls++
            return inner.all()
        }

        override fun remove(key: String) = inner.remove(key)

        override fun evidenceById(id: String): Evidence? {
            evidenceLookups++
            return inner.evidenceById(id)
        }

        override fun evidenceWithPrefix(prefix: String): List<Evidence> {
            prefixLookups++
            return inner.evidenceWithPrefix(prefix)
        }

        override fun evidenceWithPrefixAndCitation(prefix: String, citationRef: String): List<Evidence> {
            prefixLookups++
            return inner.evidenceWithPrefixAndCitation(prefix, citationRef)
        }

        override fun beliefsWithRelation(relation: String): List<Belief> {
            relationLookups++
            return inner.beliefsWithRelation(relation)
        }

        override fun beliefsWithSubject(subject: String): List<Belief> {
            subjectLookups++
            return inner.beliefsWithSubject(subject)
        }
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase(dbName)
        db = open()
    }

    @After
    fun tearDown() {
        db.close()
        context.deleteDatabase(dbName)
    }

    private fun open(): VorvDatabase = Room.databaseBuilder(context, VorvDatabase::class.java, dbName)
        .allowMainThreadQueries()
        .addMigrations(*VorvDatabase.ALL_MIGRATIONS)
        .build()

    @Test
    fun `resolving a citation does not scan the whole store`() {
        val counting = CountingStore(RoomBeliefStore(db))
        val core = ReasoningCore(store = counting)
        core.ingestUserMessage("Alice owns the bag.", now = 1_000L)
        core.ingestUserMessage("The bag contains the key.", now = 1_000L)

        val belief = counting.get(Term.of("alice", "owns", "bag").key)
        assertTrue(belief != null)
        val evidenceId = belief!!.evidence.single().id

        val before = counting.allCalls
        val refs = core.citationRefsOf(listOf(evidenceId))

        assertEquals(listOf(evidenceId), refs)
        assertEquals("the store was walked to resolve one citation", before, counting.allCalls)
        assertTrue("the citation was resolved by an evidence lookup", counting.evidenceLookups > 0)
    }

    @Test
    fun `a citation still resolves after the store is reloaded from Room`() {
        val core = ReasoningCore(store = RoomBeliefStore(db))
        core.ingestUserMessage("The spare key is in the red drawer.", now = 1_000L)
        val belief = core.store.get(Term.of("spare key", "located-in", "red drawer").key)
        assertTrue(belief != null)
        val evidenceId = belief!!.evidence.single().id

        db.close()
        db = open()
        val reopened = ReasoningCore(store = RoomBeliefStore(db))

        assertEquals(listOf(evidenceId), reopened.citationRefsOf(listOf(evidenceId)))
        assertNull(reopened.citationRefOf("no-such-evidence"))
    }

    @Test
    fun `the bridge finds its own evidence rows without walking the store`() = kotlinx.coroutines.runBlocking {
        val counting = CountingStore(RoomBeliefStore(db))
        val core = ReasoningCore(store = counting)
        val reader = KnowledgeFlatMemoryReader(db)
        val sync = FlatMemorySynchronizer(
            reader = reader,
            store = counting,
            maintenance = core.maintenance,
            workingMemory = core.workingMemory,
        )
        db.knowledgeDao().upsert(
            host.vorv.data.entity.KnowledgeEntry(
                id = "flat-row-1",
                ts = 1_000L,
                topic = "bench",
                content = "Alice owns the bag.",
                source = "memory_write",
                citationType = "memory",
                citationRef = "flat-row-1",
                confidence = 0.9f,
            ),
        )

        val before = counting.allCalls
        val report = sync.sync()

        assertEquals(1, report.imported)
        assertEquals("the bridge walked the whole store", before, counting.allCalls)
        assertTrue("the bridge asked for its own rows by prefix", counting.prefixLookups > 0)
    }

    @Test
    fun `bridge evidence is found by prefix after a reload from Room`() = kotlinx.coroutines.runBlocking {
        val core = ReasoningCore(store = RoomBeliefStore(db))
        val sync = FlatMemorySynchronizer(
            reader = KnowledgeFlatMemoryReader(db),
            store = core.store,
            maintenance = core.maintenance,
            workingMemory = core.workingMemory,
        )
        db.knowledgeDao().upsert(
            host.vorv.data.entity.KnowledgeEntry(
                id = "flat-row-2",
                ts = 1_000L,
                topic = "bench",
                content = "Alice owns the bag.",
                source = "memory_write",
                citationType = "memory",
                citationRef = "flat-row-2",
                confidence = 0.9f,
            ),
        )
        sync.sync()

        db.close()
        db = open()
        val reopened = RoomBeliefStore(db)
        val owned = reopened.evidenceWithPrefix(FlatMemorySynchronizer.EVIDENCE_PREFIX)
        assertEquals(1, owned.size)
        assertEquals("flat-row-2", owned.single().citationRef)
        assertEquals(
            Term.of("alice", "owns", "bag").key,
            owned.single().beliefKey,
        )
    }

    @Test
    fun `answering a question does not walk the whole store`() = kotlinx.coroutines.runBlocking {
        val counting = CountingStore(RoomBeliefStore(db))
        val core = ReasoningCore(store = counting)
        // Facts of several relations, so a store-wide walk would be visible.
        core.ingestUserMessage("The spare key is in the red drawer.", now = 1_000L)
        core.ingestUserMessage("Alice owns the bag.", now = 1_000L)
        core.ingestUserMessage("The bag contains the key.", now = 1_000L)
        core.ingestUserMessage("The server port is 8080.", now = 1_000L)

        val before = counting.allCalls
        val result = core.query("Where is the spare key?", now = 2_000L)

        assertTrue(result.toString(), result is InferenceResult.Proven)
        assertEquals("the whole store was walked to answer one question", before, counting.allCalls)
        assertTrue("the question read only the relations it needs", counting.relationLookups > 0)
    }

    @Test
    fun `a correction finds the beliefs it conflicts with by subject`() = kotlinx.coroutines.runBlocking {
        val counting = CountingStore(RoomBeliefStore(db))
        val core = ReasoningCore(store = counting)
        core.ingestUserMessage("The spare key is in the red drawer.", now = 1_000L)
        core.ingestUserMessage("The server port is 8080.", now = 1_000L)

        val before = counting.allCalls
        core.ingestUserMessage(
            "No, the spare key moved to the blue box.",
            taskId = "task-1",
            now = 2_000L,
        )

        assertEquals("the whole store was walked to find the conflict", before, counting.allCalls)
        assertTrue("the conflict was found by subject", counting.subjectLookups > 0)
        val red = core.store.get(Term.of("spare key", "located-in", "red drawer").key)
        assertTrue(red != null)
        assertTrue("the old location is now contradicted", red!!.truth.isContradictory)
        val blue = core.store.get(Term.of("spare key", "located-in", "blue box").key)
        assertTrue(blue != null)
        assertEquals(1, blue!!.activeEvidence().size)
    }
}
