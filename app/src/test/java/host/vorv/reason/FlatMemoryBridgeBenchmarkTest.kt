package host.vorv.reason

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import host.vorv.data.VorvDatabase
import host.vorv.data.entity.KnowledgeEntry
import host.vorv.kernel.KernelApi
import host.vorv.kernel.KernelEventSink
import host.vorv.kernel.ToolExecutor
import host.vorv.llm.Llm
import host.vorv.tools.ftsQuery
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

/**
 * The flat-memory bridge measured against the legacy retrieval path
 * (docs/PLAN-REASONING-CORE.md §7).
 *
 * Every case is seeded ONLY as flat `knowledge` rows — the way a fact the user
 * asked to remember is stored. Nothing is ingested as a user message, so the
 * truth layer can only know a fact if the bridge imports it.
 *
 *  - legacy arm: the pre-change retrieval path (`searchFts` / `searchLike`,
 *    ordered by ts, limit 5). It returns stored text; a derived answer needs
 *    the model, and the model is counted as one model call.
 *  - bridge arm: the real production classes — `FlatMemorySynchronizer`,
 *    `ReasoningKernel`, `RoomBeliefStore`, `InferenceEngine`, `Controller` —
 *    over a real Room database. The model is forbidden to run, so an answer
 *    can only come from a proof.
 *
 * What this measures: whether a flat stored fact can answer a question without
 * a model call, and whether a deduction over flat facts can be answered at
 * all by the legacy path.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class FlatMemoryBridgeBenchmarkTest {

    private lateinit var context: Context
    private lateinit var db: VorvDatabase
    private val dbName = "flat-memory-bridge-bench.db"

    private data class Case(
        val id: String,
        val family: String,
        val query: String,
        val facts: List<String>,
        /** The text the answer must contain. */
        val expect: List<String>,
        /** The text the answer must not contain. */
        val forbid: List<String> = emptyList(),
        /** The flat row ids the proof must cite. */
        val expectCitations: Int = 1,
    )

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase(dbName)
        db = Room.databaseBuilder(context, VorvDatabase::class.java, dbName)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        runBlocking { runCatching { db.close() } }
        context.deleteDatabase(dbName)
    }

    private suspend fun put(content: String, ts: Long = 1_800_000_000_000L): String {
        val id = UUID.randomUUID().toString()
        db.knowledgeDao().upsert(
            KnowledgeEntry(
                id = id,
                ts = ts,
                topic = "bench",
                content = content,
                source = "memory_write",
                citationType = "memory",
                citationRef = id,
                confidence = 0.9f,
            ),
        )
        return id
    }

    private fun cases(): List<Case> = listOf(
        Case(
            "B1", "B", "Where is the spare key?",
            facts = listOf("The spare key is in the red drawer."),
            expect = listOf("spare key", "red drawer"),
        ),
        Case(
            "B2", "B", "Who owns the key?",
            facts = listOf("Alice owns the bag.", "The bag contains the key."),
            expect = listOf("alice owns the key"),
            expectCitations = 2,
        ),
        Case(
            "B3", "B", "Where is the key?",
            facts = listOf("The bag is in the car.", "The key is in the bag."),
            expect = listOf("key is in the car"),
            expectCitations = 2,
        ),
        Case(
            "B4", "B", "What does Node0 link to?",
            facts = listOf(
                "Node0 links to Node1.",
                "Node1 links to Node2.",
                "Node2 links to Z.",
                "Distractor 1 mentions nothing relevant.",
                "Distractor 2 mentions nothing relevant.",
            ),
            expect = listOf("node0 links to the z"),
            expectCitations = 3,
        ),
        Case(
            "B5", "B", "What is the server port?",
            facts = listOf("The server port is 8080."),
            expect = listOf("8080"),
            forbid = listOf("9090"),
        ),
        Case(
            "B6", "B", "Is the key in old.keystore?",
            facts = listOf("The key is not in old.keystore."),
            expect = listOf("not", "old.keystore"),
        ),
    )

    /** The legacy retrieval path: stored text, no truth value, no deduction. */
    private suspend fun legacyRecall(query: String): String {
        val fts = ftsQuery(query)
        val rows = if (fts == null) emptyList() else
            runCatching { db.knowledgeDao().searchFts(fts, 5) }.getOrDefault(emptyList())
                .ifEmpty { db.knowledgeDao().searchLike(query, 5) }
        return if (rows.isEmpty()) {
            "No memories matched '$query'."
        } else {
            rows.joinToString("\n") { m ->
                val preview = if (m.content.length > 200) m.content.take(200) + "…" else m.content
                "[id=${m.id.take(8)}] ${m.topic}: $preview"
            }
        }
    }

    private class NoModel : Llm {
        override val label = "must-not-run"
        override suspend fun step(
            messages: List<Llm.Message>,
            tools: List<Llm.ToolSpec>,
        ): Llm.LlmResponse = error("the model must not be called when a proof answers")
    }

    private class Sink : KernelEventSink {
        override suspend fun logEpisode(kind: String, summary: String, detailsJson: String) {}
        override suspend fun insertToolCall(call: host.vorv.data.entity.ToolCall) {}
        override suspend fun recordSkillResult(toolName: String, ok: Boolean) {}
        override suspend fun setTaskIterations(taskId: String, iterations: Int) {}
    }

    private class CountingKernelApi : KernelApi {
        var calls = 0
        private val flow = MutableSharedFlow<host.vorv.kernel.TraceStep>()
        override val trace: SharedFlow<host.vorv.kernel.TraceStep> = flow
        override suspend fun emitTelemetry(tokensPerSecond: Float, generateMs: Long, engine: String) {}
        override suspend fun run(
            taskId: String,
            prompt: String,
            llm: Llm,
            workspaceUri: String?,
            confirm: (suspend (String) -> Boolean)?,
            decide: (suspend (String) -> host.vorv.agent.ConsentDecision)?,
            decidePlan: (suspend (host.vorv.agent.ConsentRequest) -> host.vorv.agent.ConsentDecision)?,
        ): KernelApi.TaskResult {
            calls++
            return KernelApi.TaskResult(true, "delegated", 1, emptyList(), 0)
        }
    }

    @Test
    fun `flat memory facts answer without a model call`() = runBlocking {
        var legacyCorrect = 0
        var bridgeCorrect = 0
        var modelCalls = 0
        val total = cases().size

        for (case in cases()) {
            // ---- legacy arm: retrieval only.
            db.clearAllTables()
            case.facts.forEachIndexed { index, fact -> put(fact, 1_800_000_000_000L + index) }
            val legacyOut = legacyRecall(case.query)
            // The legacy path can only hand the model stored text. It is
            // "correct" when the text a reader needs is among the rows it
            // returns — which is a claim about retrieval, not about truth.
            val legacyOk = case.expect.all { legacyOut.contains(it, ignoreCase = true) }
            if (legacyOk) legacyCorrect++

            // ---- bridge arm: the real production path.
            db.clearAllTables()
            val rowIds = case.facts.mapIndexed { index, fact -> put(fact, 1_800_000_000_000L + index) }
            val core = ReasoningCore(RoomBeliefStore(db))
            val synchronizer = FlatMemorySynchronizer(
                reader = KnowledgeFlatMemoryReader(db.knowledgeDao()),
                store = core.store,
                maintenance = core.maintenance,
                workingMemory = core.workingMemory,
            )
            val wrapped = CountingKernelApi()
            val kernel = ReasoningKernel(
                wrapped = wrapped,
                core = core,
                tools = emptyList(),
                toolExecutor = ToolExecutor(emptyList(), Sink(), context.cacheDir),
                synchronizer = synchronizer,
            )
            val result = kernel.run("bench-${case.id}", case.query, NoModel(), null, null, null, null)
            val cited = result.citations.map { it.ref }.toSet()
            val ok = result.ok &&
                case.expect.all { result.answer.contains(it, ignoreCase = true) } &&
                case.forbid.none { result.answer.contains(it, ignoreCase = true) } &&
                rowIds.count { cited.contains(it) } >= minOf(case.expectCitations, rowIds.size) &&
                wrapped.calls == 0
            if (ok) bridgeCorrect++
            println(
                "BRIDGE-BENCH case=${case.id} family=${case.family} bridge=$ok legacy=$legacyOk " +
                    "modelCalls=${wrapped.calls} citations=${cited.size} " +
                    "answer=${result.answer.replace('\n', ' ').take(80)}",
            )
        }

        println("BRIDGE-BENCH total=$total legacy=$legacyCorrect/$total bridge=$bridgeCorrect/$total modelCalls=$modelCalls")
        assertTrue("the bridge must answer every flat-memory case", bridgeCorrect == total)
        assertTrue(
            "the bridge must not beat the legacy path on stored facts",
            bridgeCorrect >= legacyCorrect,
        )
    }
}
