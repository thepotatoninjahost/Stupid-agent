package host.vorv.reason

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import host.vorv.data.VorvDatabase
import host.vorv.data.entity.KnowledgeEntry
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
import java.util.UUID

/**
 * The flat-memory -> symbolic-belief bridge (docs/PLAN-REASONING-CORE.md §7).
 *
 * These tests use the real Room database and the real classes, so they say
 * something about the production path and not about a mock.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class FlatMemorySynchronizationTest {
    private lateinit var context: Context
    private lateinit var db: VorvDatabase
    private lateinit var core: ReasoningCore
    private lateinit var sync: FlatMemorySynchronizer
    private val dbName = "flat-memory-sync-test.db"

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase(dbName)
        db = open()
        core = ReasoningCore(store = RoomBeliefStore(db))
        sync = FlatMemorySynchronizer(
            reader = KnowledgeFlatMemoryReader(db),
            store = core.store,
            maintenance = core.maintenance,
            workingMemory = core.workingMemory,
        )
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

    private suspend fun put(
        content: String,
        topic: String = "bench",
        source: String = "memory_write",
        confidence: Float = 0.9f,
        ts: Long = 1_000L,
        supersedesId: String? = null,
    ): String {
        val id = UUID.randomUUID().toString()
        db.knowledgeDao().upsert(
            KnowledgeEntry(
                id = id,
                ts = ts,
                topic = topic,
                content = content,
                source = source,
                citationType = "memory",
                citationRef = id,
                confidence = confidence,
                supersedesId = supersedesId,
            ),
        )
        return id
    }

    @Test
    fun `active flat rows become beliefs and derive an answer`() = runBlocking {
        val ownsId = put("Alice owns the bag.")
        val containsId = put("The bag contains the key.")

        val report = sync.sync()
        assertEquals(2, report.imported)

        val result = core.query("Who owns the key?", now = 2_000L)
        assertTrue(result.toString(), result is InferenceResult.Proven)
        val proven = result as InferenceResult.Proven
        assertEquals("alice", proven.term.subject)
        assertEquals("owns", proven.term.relation)
        assertEquals("key", proven.term.objectValue)
        val rule = proven.derivation as Derivation.Rule
        assertEquals("owns-through-contains", rule.ruleId)

        // The proof cites the flat rows themselves, not a tool-call id.
        val cited = proven.derivation.evidenceIds.flatMap { id ->
            core.store.all().flatMap { b -> b.evidence.filter { it.id == id } }
        }
        assertEquals(2, cited.size)
        assertEquals(setOf(ownsId, containsId), cited.map { it.citationRef }.toSet())
    }

    @Test
    fun `refreshing twice imports nothing twice`() = runBlocking {
        put("Alice owns the bag.")
        put("The bag contains the key.")
        sync.sync()
        val after = core.store.all().associate { it.key to it.truth.positive }

        val second = sync.sync()
        assertEquals(0, second.imported)
        val again = core.store.all().associate { it.key to it.truth.positive }
        assertEquals(after, again)
        for (belief in core.store.all()) {
            assertEquals("no duplicated evidence on ${belief.key}", 1, belief.activeEvidence().size)
        }
    }

    @Test
    fun `forgetting a flat row invalidates the derived answer`() = runBlocking {
        put("Alice owns the bag.")
        val containsId = put("The bag contains the key.")
        sync.sync()
        assertTrue(core.query("Who owns the key?", now = 2_000L) is InferenceResult.Proven)

        db.knowledgeDao().forget(containsId, 3_000L)
        val report = sync.sync()
        assertEquals(1, report.retracted)
        val after = core.query("Who owns the key?", now = 4_000L)
        assertTrue(after.toString(), after is InferenceResult.Unknown)
        val containsBelief = core.store.get(Term.of("bag", "contains", "key").key)
        assertNotNull(containsBelief)
        assertEquals(0, containsBelief!!.activeEvidence().size)
    }

    @Test
    fun `a superseding row retires the old premise and imports the new one`() = runBlocking {
        val oldId = put("The bag contains the old key.")
        put("Alice owns the bag.")
        sync.sync()
        val oldBelief = core.store.get(Term.of("bag", "contains", "old key").key)
        assertNotNull("the old premise was imported first", oldBelief)
        assertEquals(1, oldBelief!!.activeEvidence().size)

        val newId = put("The bag contains the key.", supersedesId = oldId)
        val report = sync.sync()
        assertEquals("the superseded premise lost its evidence", 1, report.retracted)
        assertEquals("the replacement premise was imported", 1, report.imported)

        val retired = core.store.get(Term.of("bag", "contains", "old key").key)
        assertNotNull(retired)
        assertEquals(0, retired!!.activeEvidence().size)
        val fresh = core.store.get(Term.of("bag", "contains", "key").key)
        assertNotNull(fresh)
        assertEquals(1, fresh!!.activeEvidence().size)
        assertEquals(newId, fresh.activeEvidence().single().citationRef)
    }

    @Test
    fun `a statement the user already said is not counted twice`() = runBlocking {
        core.ingestUserMessage("Alice owns the bag.", taskId = "task-1", now = 1_000L)
        put("Alice owns the bag.", source = "memory_write")
        val report = sync.sync()
        assertEquals(0, report.imported)

        val belief = core.store.get(Term.of("alice", "owns", "bag").key)
        assertNotNull(belief)
        assertEquals("one piece of evidence, not two", 1, belief!!.activeEvidence().size)
        assertEquals(0.6 * Truth.SCALE, belief.truth.positive, 1e-9)
    }

    @Test
    fun `lesson prose is not imported as a relation`() = runBlocking {
        put(
            "App job for \"notes\": planned write the file. Outcome: worked. Failures: none. " +
                "Fixed by: none. Phone test: not run.",
            topic = "app-job-notes",
            source = "app-job",
            confidence = 0.85f,
        )
        val report = sync.sync()
        assertEquals(0, report.imported)
        assertTrue(core.store.all().isEmpty())
    }

    @Test
    fun `a memory_write already observed by the tool is not imported a second time`() = runBlocking {
        // The production path: the tool wrote the row and the task observed it.
        val id = put("The server port is 8080.")
        core.observeToolResult(
            toolName = "memory_write",
            inputJson = """{"topic":"server","content":"The server port is 8080."}""",
            output = "Stored memory: 'server' (id=$id)",
            ok = true,
            taskId = "task-1",
            now = 1_000L,
        )
        val report = sync.sync()
        assertEquals(0, report.imported)

        val belief = core.store.get(Term.of("server port", "is", "8080").key)
        assertNotNull(belief)
        assertEquals("one piece of evidence, not two", 1, belief!!.activeEvidence().size)
    }

    @Test
    fun `a fresh process does not import the same row twice`() = runBlocking {
        put("Alice owns the bag.")
        sync.sync()

        // A new process: a new synchronizer with an empty in-memory cache,
        // over the same persisted belief store.
        val fresh = FlatMemorySynchronizer(
            reader = KnowledgeFlatMemoryReader(db),
            store = core.store,
            maintenance = core.maintenance,
            workingMemory = core.workingMemory,
        )
        val report = fresh.sync()
        assertEquals(0, report.imported)
        val belief = core.store.get(Term.of("alice", "owns", "bag").key)
        assertNotNull(belief)
        assertEquals(1, belief!!.activeEvidence().size)
        // Room's REPLACE keeps the row count at one even if the same evidence
        // is appended twice; the confidence is what would show the double
        // count, so the truth value is asserted too.
        assertEquals(0.9 * Truth.SCALE, belief.truth.positive, 1e-5)
    }

    @Test
    fun `editing a flat row in place retires the statement it no longer makes`() = runBlocking {
        val id = put("The bag contains the old key.")
        sync.sync()
        val old = core.store.get(Term.of("bag", "contains", "old key").key)
        assertNotNull(old)
        assertEquals(1, old!!.activeEvidence().size)

        // Same row id, new content: the old statement must lose its evidence.
        db.knowledgeDao().upsert(
            KnowledgeEntry(
                id = id,
                ts = 2_000L,
                topic = "bench",
                content = "The bag contains the key.",
                source = "memory_write",
                citationType = "memory",
                citationRef = id,
                confidence = 0.9f,
            ),
        )
        val report = sync.sync()
        assertEquals("the old statement lost its evidence", 1, report.retracted)
        assertEquals("the new statement was imported", 1, report.imported)

        val retired = core.store.get(Term.of("bag", "contains", "old key").key)
        assertNotNull(retired)
        assertEquals(0, retired!!.activeEvidence().size)
        val fresh = core.store.get(Term.of("bag", "contains", "key").key)
        assertNotNull(fresh)
        assertEquals(1, fresh!!.activeEvidence().size)
    }

    @Test
    fun `an imported fact reaches the real model prompt section`() = runBlocking {
        put("The spare key is in the red drawer.")
        sync.sync()

        val section = core.promptSection("Where is the spare key?", now = 2_000L)

        assertTrue("the prompt must carry the fact: $section", section.contains("spare key"))
        assertTrue("the prompt must carry the fact: $section", section.contains("red drawer"))
    }

    @Test
    fun `a row imported first is not counted again when the tool is observed later`() = runBlocking {
        // The production order: the bridge runs before the controller decides,
        // the task's tool calls are observed after the task ends.
        val id = put("The server port is 8080.")
        sync.sync()
        assertEquals(1, core.store.get(Term.of("server port", "is", "8080").key)!!.activeEvidence().size)

        core.observeToolResult(
            toolName = "memory_write",
            inputJson = """{"topic":"server","content":"The server port is 8080."}""",
            output = "Stored memory: 'server' (id=$id)",
            ok = true,
            taskId = "task-1",
            now = 2_000L,
        )

        val belief = core.store.get(Term.of("server port", "is", "8080").key)
        assertNotNull(belief)
        assertEquals("one piece of evidence, not two", 1, belief!!.activeEvidence().size)
    }

    @Test
    fun `a row forgotten outside the read window still loses its evidence`() = runBlocking {
        val id = put("Alice owns the bag.")
        sync.sync()
        assertEquals(1, core.store.get(Term.of("alice", "owns", "bag").key)!!.activeEvidence().size)

        // The row now sits behind 2,000 newer rows, outside the read window.
        for (index in 0 until FlatMemorySynchronizer.MAX_ROWS) {
            put("Filler note $index.", ts = 2_000L + index)
        }
        db.knowledgeDao().forget(id, 9_000L)

        val report = sync.sync()
        assertEquals("the forgotten row was retired anyway", 1, report.retracted)
        val belief = core.store.get(Term.of("alice", "owns", "bag").key)
        assertNotNull(belief)
        assertEquals(0, belief!!.activeEvidence().size)
    }

    @Test
    fun `a row edited back becomes provable again`() = runBlocking {
        val id = put("The bag contains the key.")
        sync.sync()
        assertEquals(1, core.store.get(Term.of("bag", "contains", "key").key)!!.activeEvidence().size)

        db.knowledgeDao().upsert(
            KnowledgeEntry(
                id = id,
                ts = 2_000L,
                topic = "bench",
                content = "The bag contains the old key.",
                source = "memory_write",
                citationType = "memory",
                citationRef = id,
                confidence = 0.9f,
            ),
        )
        sync.sync()
        assertEquals(0, core.store.get(Term.of("bag", "contains", "key").key)!!.activeEvidence().size)

        // Edited back: the same statement, the same deterministic evidence id.
        db.knowledgeDao().upsert(
            KnowledgeEntry(
                id = id,
                ts = 3_000L,
                topic = "bench",
                content = "The bag contains the key.",
                source = "memory_write",
                citationType = "memory",
                citationRef = id,
                confidence = 0.9f,
            ),
        )
        sync.sync()
        val belief = core.store.get(Term.of("bag", "contains", "key").key)
        assertNotNull(belief)
        assertEquals("the statement is provable again", 1, belief!!.activeEvidence().size)
    }

    @Test
    fun `an unknown source is left alone`() = runBlocking {
        put("Alice owns the bag.", source = "web_fetch")
        val report = sync.sync()
        assertEquals(0, report.imported)
        assertNull(core.store.get(Term.of("alice", "owns", "bag").key))
    }

    @Test
    fun `an old active row beyond the newest window still reaches the truth layer`() = runBlocking {
        // The oldest row, behind 2,500 newer ones. A newest-N window could
        // never show it again, so its fact would be unreachable for good.
        put("Alice owns the bag.", ts = 1_000L)
        for (index in 0 until 2_500) {
            put("Filler note $index.", ts = 2_000L + index)
        }

        val report = sync.sync()

        val belief = core.store.get(Term.of("alice", "owns", "bag").key)
        assertNotNull("the old row must reach the truth layer", belief)
        assertEquals(1, belief!!.activeEvidence().size)
        assertTrue(core.query("Who owns the bag?", now = 9_000L) is InferenceResult.Proven)
        assertTrue("one refresh must stay bounded", report.scanned <= FlatMemorySynchronizer.MAX_ROWS)
    }

    @Test
    fun `the backlog drains over several bounded refreshes`() = runBlocking {
        for (index in 0 until 3_000) {
            put("Filler note $index.", ts = 1_000L + index)
        }

        var refreshes = 0
        while (refreshes < 6 && db.flatMemoryImportDao().pendingBacklog(1).isNotEmpty()) {
            val report = sync.sync()
            assertTrue("a refresh must stay bounded", report.scanned <= FlatMemorySynchronizer.MAX_ROWS)
            refreshes += 1
        }

        assertTrue("the backlog must finish", db.flatMemoryImportDao().pendingBacklog(1).isEmpty())
        assertTrue("and it must finish inside the bound", refreshes <= 3)
    }

    @Test
    fun `the import queue survives a restart and the backlog keeps draining`() = runBlocking {
        put("Alice owns the bag.", ts = 1_000L)
        for (index in 0 until 2_000) {
            put("Filler note $index.", ts = 2_000L + index)
        }
        sync.sync()

        // A new process: a new synchronizer over the same database.
        val fresh = FlatMemorySynchronizer(
            reader = KnowledgeFlatMemoryReader(db),
            store = core.store,
            maintenance = core.maintenance,
            workingMemory = core.workingMemory,
        )
        fresh.sync()

        assertTrue(
            "the backlog must not start over after a restart",
            db.flatMemoryImportDao().pendingBacklog(1).isEmpty(),
        )
        val belief = core.store.get(Term.of("alice", "owns", "bag").key)
        assertNotNull(belief)
        assertEquals("one piece of evidence, not two", 1, belief!!.activeEvidence().size)
    }

    @Test
    fun `rows stored before the queue existed are still imported`() = runBlocking {
        put("Alice owns the bag.")
        // A database written before the queue existed: no triggers, no queue
        // rows. The bridge has to find those rows anyway.
        val handle = db.openHelper.writableDatabase
        for (trigger in host.vorv.data.FlatImportTriggers.ALL) {
            val name = trigger.substringAfter("TRIGGER IF NOT EXISTS `").substringBefore("`")
            handle.execSQL("DROP TRIGGER IF EXISTS `$name`")
        }
        handle.execSQL("DELETE FROM flat_memory_imports")

        val report = sync.sync()

        assertEquals(1, report.imported)
        val belief = core.store.get(Term.of("alice", "owns", "bag").key)
        assertNotNull(belief)
        assertEquals(1, belief!!.activeEvidence().size)
    }

    @Test
    fun `a stored flat fact answers through the real reasoning kernel`() = runBlocking {
        put("Alice owns the bag.")
        put("The bag contains the key.")

        val wrapped = object : host.vorv.kernel.KernelApi {
            var calls = 0
            private val flow = kotlinx.coroutines.flow.MutableSharedFlow<host.vorv.kernel.TraceStep>()
            override val trace: kotlinx.coroutines.flow.SharedFlow<host.vorv.kernel.TraceStep> = flow
            override suspend fun emitTelemetry(tokensPerSecond: Float, generateMs: Long, engine: String) {}
            override suspend fun run(
                taskId: String,
                prompt: String,
                llm: host.vorv.llm.Llm,
                workspaceUri: String?,
                confirm: (suspend (String) -> Boolean)?,
                decide: (suspend (String) -> host.vorv.agent.ConsentDecision)?,
                decidePlan: (suspend (host.vorv.agent.ConsentRequest) -> host.vorv.agent.ConsentDecision)?,
            ): host.vorv.kernel.KernelApi.TaskResult {
                calls++
                return host.vorv.kernel.KernelApi.TaskResult(true, "delegated", 1, emptyList(), 0)
            }
        }
        val kernel = ReasoningKernel(
            wrapped = wrapped,
            core = core,
            tools = emptyList(),
            toolExecutor = host.vorv.kernel.ToolExecutor(emptyList(), FakeSink(), context.cacheDir),
            synchronizer = sync,
        )

        val result = kernel.run("task-1", "Who owns the key?", NoLlm(), null, null, null, null)

        assertTrue(result.answer, result.ok)
        assertTrue(result.answer, result.answer.contains("Alice"))
        assertEquals("the proof answered it; the wrapped kernel was not called", 0, wrapped.calls)
        assertTrue(result.citations.isNotEmpty())
    }

    @Test
    fun `the answer cites the flat row a reader can open`() = runBlocking {
        val ownsId = put("Alice owns the bag.")
        val containsId = put("The bag contains the key.")

        val wrapped = object : host.vorv.kernel.KernelApi {
            var calls = 0
            private val flow = kotlinx.coroutines.flow.MutableSharedFlow<host.vorv.kernel.TraceStep>()
            override val trace: kotlinx.coroutines.flow.SharedFlow<host.vorv.kernel.TraceStep> = flow
            override suspend fun emitTelemetry(tokensPerSecond: Float, generateMs: Long, engine: String) {}
            override suspend fun run(
                taskId: String,
                prompt: String,
                llm: host.vorv.llm.Llm,
                workspaceUri: String?,
                confirm: (suspend (String) -> Boolean)?,
                decide: (suspend (String) -> host.vorv.agent.ConsentDecision)?,
                decidePlan: (suspend (host.vorv.agent.ConsentRequest) -> host.vorv.agent.ConsentDecision)?,
            ): host.vorv.kernel.KernelApi.TaskResult {
                calls++
                return host.vorv.kernel.KernelApi.TaskResult(true, "delegated", 1, emptyList(), 0)
            }
        }
        val kernel = ReasoningKernel(
            wrapped = wrapped,
            core = core,
            tools = emptyList(),
            toolExecutor = host.vorv.kernel.ToolExecutor(emptyList(), FakeSink(), context.cacheDir),
            synchronizer = sync,
        )

        val result = kernel.run("task-1", "Who owns the key?", NoLlm(), null, null, null, null)

        assertTrue(result.answer, result.ok)
        val refs = result.citations.map { it.ref }
        // A citation chip resolves a flat memory row. An internal evidence id
        // resolves nothing a reader can open.
        assertEquals(setOf(ownsId, containsId), refs.toSet())
    }

    private class FakeSink : host.vorv.kernel.KernelEventSink {
        override suspend fun logEpisode(kind: String, summary: String, detailsJson: String) {}
        override suspend fun insertToolCall(call: host.vorv.data.entity.ToolCall) {}
        override suspend fun recordSkillResult(toolName: String, ok: Boolean) {}
        override suspend fun setTaskIterations(taskId: String, iterations: Int) {}
    }

    private class NoLlm : host.vorv.llm.Llm {
        override val label = "must-not-run"
        override suspend fun step(
            messages: List<host.vorv.llm.Llm.Message>,
            tools: List<host.vorv.llm.Llm.ToolSpec>,
        ): host.vorv.llm.Llm.LlmResponse = error("the model must not be called for a proof")
    }
}
