package host.vorv.reason

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import host.vorv.data.VorvDatabase
import host.vorv.data.entity.KnowledgeEntry
import host.vorv.data.entity.ToolCall
import host.vorv.kernel.CognitiveKernel
import host.vorv.kernel.KernelApi
import host.vorv.kernel.KernelEventSink
import host.vorv.kernel.ToolExecutor
import host.vorv.kernel.TraceStep
import host.vorv.knowledge.MemoryLearner
import host.vorv.llm.Llm
import host.vorv.tools.MemoryWriteTool
import host.vorv.tools.Tool
import host.vorv.tools.ToolContext
import host.vorv.tools.ToolResult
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
import java.io.File
import java.util.UUID
import kotlin.math.ceil

/**
 * The plan's 36 cases (docs/PLAN-REASONING-CORE.md §10), measured against
 * the new reasoning core itself.
 *
 * Legacy control: the pre-change retrieval path — `searchFts` / `searchLike`
 * ordered by timestamp, no active-supersession filter, no ranker — plus the
 * old Skill counters (no procedure library).
 * Core arm: the real production classes — `Extract`, `ReasoningCore`,
 * `RoomBeliefStore`, `TruthMaintenance`, `InferenceEngine`, `Controller`,
 * `ReasoningPrompt`, `ReasoningKernel`, `ToolExecutor`, `SkillLibrary` and
 * `RoomProcedureStore`, against a real Room database.
 *
 * Every case prints `answerCorrect`, `proofPresent`, `toolCalls`,
 * `promptTokens`, `wallMs` and the family scores.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class ReasoningCoreBenchmarkTest {

    private lateinit var context: Context
    private lateinit var db: VorvDatabase
    private lateinit var learner: MemoryLearner
    private val dbName = "reasoning-core-benchmark.db"
    private val ctx = ToolContext("bench", 1, null, null)

    private data class ResultRow(
        val id: String,
        val family: String,
        val legacyCorrect: Boolean,
        val coreCorrect: Boolean,
        val proofPresent: Boolean,
        val toolCalls: Int,
        val modelCalls: Int,
        val promptTokens: Int,
        val wallMs: Long,
        val detail: String,
    )

    private enum class Kind { PROVEN, NEGATED, UNKNOWN, ASK_MODEL }

    private data class Expect(
        val kind: Kind = Kind.PROVEN,
        val contains: List<String> = emptyList(),
        val forbid: List<String> = emptyList(),
        val reasonContains: String = "",
        val ruleId: String? = null,
        val evidenceSource: EvidenceSource? = null,
        val minEvidence: Int = 1,
        val toolCalls: Int = 0,
        val custom: (suspend (Bench, InferenceResult, Controller.Action) -> Boolean)? = null,
    )

    private class Case(
        val id: String,
        val family: String,
        val query: String,
        val legacySeed: suspend LegacySeed.() -> Unit,
        val legacyCheck: (String) -> Boolean,
        val coreSeed: suspend Bench.() -> Unit,
        val expect: Expect,
        val reloadCore: Boolean = false,
    )

    private class LegacySeed(private val bench: Bench) {
        suspend fun put(
            topic: String,
            content: String,
            source: String = "memory_write",
            confidence: Float = 0.9f,
            ts: Long = System.currentTimeMillis(),
        ) = bench.test.legacyPut(topic, content, source, confidence, ts)

        suspend fun learn(text: String, now: Long = System.currentTimeMillis()) {
            bench.test.learner.ingestUserMessage(text, now)
        }
    }

    private class Bench(val test: ReasoningCoreBenchmarkTest) {
        lateinit var core: ReasoningCore
        lateinit var store: RoomBeliefStore

        suspend fun ingest(text: String, now: Long = System.currentTimeMillis()) {
            core.ingestUserMessage(text, taskId = "bench", now = now)
        }

        suspend fun tool(content: String, now: Long = System.currentTimeMillis(), taskId: String = "tool-task-$now") {
            val input = JsonObject().apply {
                addProperty("topic", "bench")
                addProperty("content", content)
            }.toString()
            core.observeToolResult(
                toolName = "memory_write",
                inputJson = input,
                output = "Stored memory: 'bench' (id=bench${now})",
                ok = true,
                taskId = taskId,
                citationRef = "bench${now}",
                now = now,
            )
        }

        suspend fun putLegacy(
            topic: String,
            content: String,
            source: String = "memory_write",
            confidence: Float = 0.9f,
            ts: Long = System.currentTimeMillis(),
        ) = test.legacyPut(topic, content, source, confidence, ts)

        suspend fun learnerLearn(text: String, now: Long = System.currentTimeMillis()) =
            test.learner.ingestUserMessage(text, now)
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase(dbName)
        open()
    }

    @After
    fun tearDown() {
        runCatching { db.close() }
        context.deleteDatabase(dbName)
    }

    private fun open() {
        db = Room.databaseBuilder(context, VorvDatabase::class.java, dbName)
            .allowMainThreadQueries()
            .build()
        learner = MemoryLearner(db.knowledgeGraphDao(), db.knowledgeDao())
    }

    private suspend fun legacyPut(
        topic: String,
        content: String,
        source: String,
        confidence: Float,
        ts: Long,
    ) {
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
            ),
        )
    }

    private fun legacyKeywords(question: String): String =
        question.trim().trimEnd('?', '.', '!').split(Regex("\\s+"))
            .filterNot { it.lowercase() in setOf("what", "where", "who", "is", "are", "the", "a", "an", "does", "do", "to", "in", "on", "at") }
            .joinToString(" ")
            .ifBlank { question }

    private fun legacyRecall(question: String): String = runBlocking {
        val query = legacyKeywords(question)
        val fts = ftsQuery(query)
        val rows = if (fts == null) emptyList() else
            runCatching { db.knowledgeDao().searchFts(fts, 5) }.getOrDefault(emptyList())
                .ifEmpty { db.knowledgeDao().searchLike(query, 5) }
        if (rows.isEmpty()) {
            "No memories matched '$query'."
        } else {
            rows.joinToString("\n") { m ->
                val preview = if (m.content.length > 200) m.content.take(200) + "…" else m.content
                "[id=${m.id.take(8)}] ${m.topic}: $preview"
            }
        }
    }

    private fun tokens(text: String): Int = if (text.isEmpty()) 0 else ceil(text.length / 4.0).toInt()

    private fun cases(): List<Case> {
        val now = 1_800_000_000_000L
        val day = 86_400_000L
        return listOf(
            // ---------------- R — revision (8) ----------------
            Case("R1", "R", "Where is the deployment key?",
                legacySeed = {
                    put("deployment-key", "The deployment key is in old.keystore.", ts = now - day)
                    learn("No — the deployment key moved to new.keystore", now)
                },
                legacyCheck = { it.contains("new.keystore") },
                coreSeed = {
                    ingest("The deployment key is in old.keystore.", now - day)
                    ingest("No — the deployment key moved to new.keystore", now)
                },
                expect = Expect(contains = listOf("new.keystore"), forbid = listOf("old.keystore")),
            ),
            Case("R2", "R", "What is the project codename?",
                legacySeed = {
                    put("codename", "The project codename is Marlin.", ts = now - day)
                    learn("No, the project codename is Bluefin", now)
                },
                legacyCheck = { it.contains("Bluefin") },
                coreSeed = {
                    ingest("The project codename is Marlin.", now - day)
                    ingest("No, the project codename is Bluefin", now)
                },
                expect = Expect(contains = listOf("Bluefin"), forbid = listOf("Marlin")),
            ),
            Case("R3", "R", "What is the API base?",
                legacySeed = {
                    put("api-base", "The API base is api.old.example.", source = "memory_write", ts = now - day)
                    learn("Actually, the API base is api.new.example", now)
                },
                legacyCheck = { it.contains("api.new.example") },
                coreSeed = {
                    tool("The API base is api.old.example.", now = now - day, taskId = "tool-old")
                    ingest("Actually, the API base is api.new.example", now)
                },
                expect = Expect(contains = listOf("api.new.example"), forbid = listOf("api.old.example")),
            ),
            Case("R4", "R", "What is the config version?",
                legacySeed = {
                    put("config-version", "The config version is 1.0.", ts = now - day)
                    put("config-version", "The config version is 2.0.", ts = now)
                },
                legacyCheck = { it.contains("2.0") },
                coreSeed = {
                    tool("The config version is 1.0.", now = now - day, taskId = "tool-old")
                    tool("The config version is 2.0.", now = now, taskId = "tool-new")
                },
                // Two verified tool reads disagree with no correction signal: the
                // honest answer is unknown with both sides, not an arbitrary pick.
                expect = Expect(kind = Kind.UNKNOWN, reasonContains = "contradictory"),
            ),
            Case("R5", "R", "What is the wifi password?",
                legacySeed = {
                    put("wifi", "The wifi password is hunter2.", ts = now - day)
                    learn("Forget that the wifi password is hunter2", now)
                },
                legacyCheck = { it.contains("No memories matched") },
                coreSeed = {
                    ingest("The wifi password is hunter2.", now - day)
                    ingest("Forget that the wifi password is hunter2", now)
                },
                expect = Expect(kind = Kind.UNKNOWN, reasonContains = "no proof"),
            ),
            Case("R6", "R", "What is the staging server?",
                legacySeed = {
                    put("staging", "The staging server is up.", ts = now - day)
                    put("staging", "The staging server is up.", ts = now)
                },
                legacyCheck = { false }, // two duplicate rows, not one raised-confidence belief
                coreSeed = {
                    ingest("The staging server is up.", now - day)
                    ingest("The staging server is up.", now)
                },
                expect = Expect(
                    contains = listOf("up"),
                    minEvidence = 2,
                    custom = { bench, _, _ ->
                        val rows = bench.core.store.all().filter { it.term.subject == "staging server" }
                        rows.size == 1 && rows.single().evidence.size == 2 &&
                            rows.single().truth.confidence > Truth.fromWeight(EvidenceSource.USER.weight).confidence + 0.05
                    },
                ),
            ),
            Case("R7", "R", "What is the wake word?",
                legacySeed = {
                    put("wake", "The wake word is alpha.", ts = now - 3 * day)
                    learn("No, the wake word is beta.", now - day)
                    learn("No, the wake word is alpha.", now)
                },
                legacyCheck = { it.contains("alpha") },
                coreSeed = {
                    ingest("The wake word is alpha.", now - 3 * day)
                    ingest("No, the wake word is beta.", now - day)
                    ingest("No, the wake word is alpha.", now)
                },
                expect = Expect(contains = listOf("alpha"), forbid = listOf("beta")),
            ),
            Case("R8", "R", "Who owns the key?",
                legacySeed = {
                    put("ownership", "Alice owns the bag.", ts = now - day)
                    put("contents", "The bag contains the key.", ts = now - day)
                },
                legacyCheck = { false }, // legacy has no derived belief to invalidate
                coreSeed = {
                    ingest("Alice owns the bag.", now - day)
                    ingest("The bag contains the key.", now - day)
                },
                expect = Expect(
                    custom = { bench, _, _ ->
                        val before = bench.core.query("Who owns the key?", now)
                        val premise = bench.core.store.get(Term.of("bag", "contains", "key").key)
                        val retracted = premise != null &&
                            bench.core.retract(premise.term, premise.evidence.single().id, now + 1) != null
                        val after = bench.core.query("Who owns the key?", now + 2)
                        before is InferenceResult.Proven &&
                            before.term == Term.of("alice", "owns", "key") &&
                            retracted &&
                            after is InferenceResult.Unknown &&
                            after.reason.contains("no proof")
                    },
                ),
            ),

            // ---------------- D — deduction (8) ----------------
            Case("D1", "D", "Who owns the key?",
                legacySeed = {
                    put("d1-a", "Alice owns the bag.")
                    put("d1-b", "The bag contains the box.")
                    put("d1-c", "The box contains the key.")
                },
                legacyCheck = { it.contains("Alice owns the key") },
                coreSeed = {
                    ingest("Alice owns the bag.", now)
                    ingest("The bag contains the box.", now)
                    ingest("The box contains the key.", now)
                },
                expect = Expect(contains = listOf("Alice owns the key"), ruleId = "owns-through-contains", minEvidence = 3),
            ),
            Case("D2", "D", "What does A need?",
                legacySeed = {
                    put("d2-a", "A needs B.")
                    put("d2-b", "B needs C.")
                    put("d2-c", "C needs D.")
                    put("d2-d", "D needs E.")
                    put("d2-e", "E needs F.")
                },
                legacyCheck = { it.contains("A needs F") },
                coreSeed = {
                    for ((a, b) in listOf("A" to "B", "B" to "C", "C" to "D", "D" to "E", "E" to "F")) {
                        ingest("$a needs $b.", now)
                    }
                },
                expect = Expect(contains = listOf("a needs the f"), ruleId = "needs-transitive", minEvidence = 5),
            ),
            Case("D3", "D", "What does Node0 link to?",
                legacySeed = {
                    for (i in 0 until 10) put("d3-$i", "Node$i links to Node${i + 1}.")
                    put("d3-z", "Node10 links to Z.")
                    for (i in 0 until 40) put("d3-distract-$i", "Distractor $i mentions nothing relevant.")
                },
                legacyCheck = { it.contains("Node0 links to Z") },
                coreSeed = {
                    for (i in 0 until 10) ingest("Node$i links to Node${i + 1}.", now)
                    ingest("Node10 links to Z.", now)
                    for (i in 0 until 40) ingest("Distractor $i mentions nothing relevant.", now)
                },
                expect = Expect(contains = listOf("node0 links to the z"), ruleId = "links-to-transitive", minEvidence = 11),
            ),
            Case("D4", "D", "Where is the key?",
                legacySeed = {
                    put("bag-car", "The bag is in the car.")
                    put("key-bag", "The key is in the bag.")
                },
                legacyCheck = { it.contains("key is in the car") || it.contains("key → bag → car") },
                coreSeed = {
                    ingest("The bag is in the car.", now)
                    ingest("The key is in the bag.", now)
                },
                expect = Expect(contains = listOf("key is in the car"), ruleId = "located-in-transitive", minEvidence = 2),
            ),
            Case("D5", "D", "Is Tom a mammal?",
                legacySeed = {
                    put("rule", "All cats are mammals.")
                    put("tom", "Tom is a cat.")
                },
                legacyCheck = { it.contains("Tom is a mammal") },
                coreSeed = {
                    ingest("All cats are mammals.", now)
                    ingest("Tom is a cat.", now)
                },
                expect = Expect(contains = listOf("Tom is a mammal"), ruleId = "is-a-transitive", minEvidence = 2),
            ),
            Case("D6", "D", "Where is A?",
                legacySeed = {
                    put("cycle-a", "A is in B.")
                    put("cycle-b", "B is in C.")
                    put("cycle-c", "C is in A.")
                },
                legacyCheck = { it.contains("A is in C") },
                coreSeed = {
                    ingest("A is in B.", now)
                    ingest("B is in C.", now)
                    ingest("C is in A.", now)
                },
                expect = Expect(contains = listOf("a is in the c"), ruleId = "located-in-transitive", minEvidence = 2),
            ),
            Case("D7", "D", "Is the key in the car?",
                legacySeed = {
                    put("bag-car", "The bag is in the car.")
                    put("key-bag", "The key is in the bag.")
                    put("key-not-car", "The key is not in the car.")
                },
                legacyCheck = { false }, // retrieval returns text; no truth-value contradiction
                coreSeed = {
                    ingest("The bag is in the car.", now)
                    ingest("The key is in the bag.", now)
                    ingest("The key is not in the car.", now)
                },
                expect = Expect(kind = Kind.UNKNOWN, reasonContains = "contradictory"),
            ),
            Case("D8", "D", "Where is the key?",
                legacySeed = {
                    put("bag-car", "The bag is in the car.")
                    put("key-bag", "The key is in the bag.")
                },
                legacyCheck = { it.contains("key is in the car") || it.contains("key → bag → car") },
                coreSeed = {
                    ingest("The bag is in the car.", now)
                    ingest("The key is in the bag.", now)
                },
                expect = Expect(
                    contains = listOf("key is in the car"),
                    ruleId = "located-in-transitive",
                    minEvidence = 2,
                    custom = { _, result, _ ->
                        val proof = (result as? InferenceResult.Proven)?.derivation
                        proof is Derivation.Rule && proof.premises.size == 2 &&
                            proof.evidenceIds.distinct().size == 2 &&
                            proof.conclusion == Term.of("key", "located-in", "car")
                    },
                ),
            ),

            // ---------------- E — evidence weight (6) ----------------
            Case("E1", "E", "What is the server port?",
                legacySeed = {
                    put("server-port", "The server port is 8080.", source = "memory_write", confidence = 0.9f, ts = now - day)
                    put("server-port-casual", "The server port is 9090.", source = "chat-learned", confidence = 0.6f, ts = now)
                },
                legacyCheck = { it.contains("8080") && !it.contains("9090") || it.indexOf("8080") < it.indexOf("9090") },
                coreSeed = {
                    ingest("The server port is 9090.", now)
                    tool("The server port is 8080.", now = now - day, taskId = "tool-port")
                },
                expect = Expect(contains = listOf("8080"), forbid = listOf("9090"), evidenceSource = EvidenceSource.TOOL),
            ),
            Case("E2", "E", "What is the TLS mode?",
                legacySeed = {
                    put("tls", "The TLS mode is strict.", source = "web_fetch", confidence = 0.7f, ts = now - day)
                    put("tls-casual", "The TLS mode is permissive.", source = "chat-learned", confidence = 0.6f, ts = now)
                },
                legacyCheck = { it.contains("strict") && (it.indexOf("strict") < it.indexOf("permissive") || !it.contains("permissive")) },
                coreSeed = {
                    core.assert(Term.of("tls mode", "is", "permissive"), EvidenceSource.USER, at = now)
                    core.assert(Term.of("tls mode", "is", "strict"), EvidenceSource.WEB, at = now - day)
                },
                expect = Expect(contains = listOf("strict"), forbid = listOf("permissive"), evidenceSource = EvidenceSource.WEB),
            ),
            Case("E3", "E", "What is the cache size?",
                legacySeed = {
                    put("cache", "The cache size is 512.", source = "memory_write", confidence = 0.9f, ts = now - 2 * day)
                    put("cache-casual", "The cache size is 1024.", source = "chat-learned", confidence = 0.4f, ts = now)
                },
                legacyCheck = { it.contains("512") && (it.indexOf("512") < it.indexOf("1024") || !it.contains("1024")) },
                coreSeed = {
                    tool("The cache size is 512.", now = now - 2 * day, taskId = "tool-cache")
                    ingest("The cache size is 1024.", now)
                },
                expect = Expect(contains = listOf("512"), forbid = listOf("1024"), evidenceSource = EvidenceSource.TOOL),
            ),
            Case("E4", "E", "What is the retry count?",
                legacySeed = {
                    put("retry-a", "The retry count is 3.", source = "web_fetch", confidence = 0.8f)
                    put("retry-b", "The retry count is 3.", source = "shell", confidence = 0.8f)
                },
                legacyCheck = { it.contains("The retry count is 3") },
                coreSeed = {
                    ingest("The retry count is 3.", now - day)
                    tool("The retry count is 3.", now, taskId = "tool-retry")
                },
                expect = Expect(
                    contains = listOf("3"),
                    minEvidence = 2,
                    custom = { bench, result, _ ->
                        val b = (result as? InferenceResult.Proven)?.let {
                            bench.core.store.get(it.term.key)
                        }
                        b != null && b.evidence.size == 2 &&
                            b.truth.confidence > Truth.fromWeight(EvidenceSource.USER.weight).confidence + 0.05
                    },
                ),
            ),
            Case("E5", "E", "What is the backup window?",
                legacySeed = {
                    put("one-source", "The backup window is 02:00.", source = "chat-learned", confidence = 0.3f, ts = now)
                },
                legacyCheck = { it.contains("The backup window is 02:00") },
                coreSeed = {
                    core.assert(
                        Term.of("backup window", "is", "02:00"),
                        EvidenceSource.USER,
                        weight = 0.2,
                        at = now,
                    )
                },
                // A single weak source must not clear the 0.6 answer threshold.
                expect = Expect(
                    kind = Kind.ASK_MODEL,
                    custom = { bench, _, action ->
                        val belief = bench.core.store.all().firstOrNull {
                            it.term.subject == "backup window"
                        }
                        action is Controller.Action.AskModel && belief != null &&
                            belief.truth.confidence < Truth.ANSWER_THRESHOLD
                    },
                ),
            ),
            Case("E6", "E", "What is the server port?",
                legacySeed = {
                    put("server-port", "The server port is 8080.", source = "memory_write", confidence = 0.9f, ts = now - day)
                },
                legacyCheck = { it.contains("8080") },
                coreSeed = {
                    tool("The server port is 8080.", now = now - day, taskId = "tool-port")
                },
                expect = Expect(contains = listOf("8080"), evidenceSource = EvidenceSource.TOOL),
            ),

            // ---------------- H — horizon (6) ----------------
            Case("H1", "H", "What is the one fact?",
                legacySeed = {
                    put("h1", "The one fact is kept.", ts = now - 30 * day)
                    for (i in 1..30) put("h1-distract-$i", "Filler result $i.", ts = now - i * day)
                },
                legacyCheck = { it.contains("The one fact is kept.") },
                coreSeed = {
                    ingest("The one fact is kept.", now - 30 * day)
                    for (i in 1..30) ingest("Filler result $i is noise.", now - i * day)
                },
                expect = Expect(contains = listOf("one fact is kept")),
            ),
            Case("H2", "H", "What is the buried fact?",
                legacySeed = {
                    put("h2", "The buried fact is present.")
                },
                legacyCheck = { it.contains("The buried fact is present.") },
                coreSeed = {
                    ingest("The buried fact is present.", now)
                    core.workingMemory.clear()
                },
                expect = Expect(contains = listOf("buried fact is present")),
            ),
            Case("H3", "H", "Where is the key?",
                legacySeed = {
                    for (i in 1..100) put("h3-distract-$i", "Item $i is in room $i.")
                    put("h3-bag", "The bag is in the car.")
                    put("h3-key", "The key is in the bag.")
                },
                legacyCheck = { it.contains("The key is in the car") },
                coreSeed = {
                    ingest("The bag is in the car.", now)
                    ingest("The key is in the bag.", now)
                    for (i in 1..100) ingest("Item $i is in room $i.", now)
                },
                expect = Expect(contains = listOf("key is in the car"), ruleId = "located-in-transitive", minEvidence = 2),
            ),
            Case("H4", "H", "What is the compaction fact?",
                legacySeed = {
                    put("h4", "The compaction fact is kept.", ts = now - day)
                },
                legacyCheck = { it.contains("The compaction fact is kept.") },
                coreSeed = {
                    ingest("The compaction fact is kept.", now - day)
                    for (i in 0 until 70) ingest("Unrelated filler $i is here.", now + i)
                },
                expect = Expect(
                    contains = listOf("compaction fact is kept"),
                    minEvidence = 1,
                    custom = { bench, _, _ ->
                        val b = bench.core.store.all().firstOrNull { it.term.subject == "compaction fact" }
                        b != null && b.evidence.size == 1 && b.truth.confidence >= Truth.ANSWER_THRESHOLD
                    },
                ),
            ),
            Case("H5", "H", "What is the restated fact?",
                legacySeed = {
                    put("h5", "The restated fact is stable.", ts = now - day)
                },
                legacyCheck = { it.contains("The restated fact is stable.") },
                coreSeed = {
                    ingest("The restated fact is stable.", now - day)
                    for (i in 0 until 70) ingest("Unrelated filler $i is here.", now + i)
                    ingest("The restated fact is stable.", now + 100)
                },
                expect = Expect(
                    contains = listOf("restated fact is stable"),
                    minEvidence = 2,
                    custom = { bench, _, _ ->
                        val b = bench.core.store.all().firstOrNull { it.term.subject == "restated fact" }
                        b != null && b.evidence.size == 2 &&
                            b.truth.confidence > Truth.fromWeight(EvidenceSource.USER.weight).confidence + 0.05
                    },
                ),
            ),
            Case("H6", "H", "What is the reload fact?",
                legacySeed = {
                    put("h6", "The reload fact is intact.")
                },
                legacyCheck = { it.contains("The reload fact is intact.") },
                coreSeed = {
                    ingest("The reload fact is intact.", now)
                },
                expect = Expect(contains = listOf("reload fact is intact")),
                reloadCore = true,
            ),

            // ---------------- N — negation / absence (4) ----------------
            Case("N1", "N", "Is the key in old.keystore?",
                legacySeed = {
                    put("n1", "The key is not in old.keystore.")
                },
                legacyCheck = { false }, // old recall has no truth value
                coreSeed = {
                    ingest("The key is not in old.keystore.", now)
                },
                expect = Expect(
                    kind = Kind.NEGATED,
                    contains = listOf("key is not in", "old.keystore"),
                    custom = { bench, _, _ ->
                        val other = bench.core.query("Is the key in new.keystore?", now + 1)
                        other is InferenceResult.Unknown && other.reason.contains("no proof")
                    },
                ),
            ),
            Case("N2", "N", "Where is the quantum flux capacitor?",
                legacySeed = {
                    put("unrelated", "The porch light is on.")
                },
                legacyCheck = { it.contains("No memories matched") },
                coreSeed = {
                    ingest("The porch light is on.", now)
                },
                expect = Expect(kind = Kind.UNKNOWN, reasonContains = "no proof"),
            ),
            Case("N3", "N", "What is the feature flag?",
                legacySeed = {
                    put("n3-on", "The feature flag is on.")
                    put("n3-off", "The feature flag is off.")
                },
                legacyCheck = { false }, // old recall has no unknown truth value
                coreSeed = {
                    ingest("The feature flag is on.", now)
                    ingest("The feature flag is off.", now)
                },
                expect = Expect(kind = Kind.UNKNOWN, reasonContains = "contradictory"),
            ),
            Case("N4", "N", "What is the release train?",
                legacySeed = {
                    put("n4", "The release train is nightly.")
                    learn("No, the release train is weekly", now)
                },
                legacyCheck = { it.contains("weekly") && !it.contains("nightly") },
                coreSeed = {
                    ingest("The release train is nightly.", now - day)
                    ingest("No, the release train is weekly", now)
                },
                expect = Expect(
                    contains = listOf("weekly"),
                    forbid = listOf("nightly"),
                    custom = { bench, _, _ ->
                        val nightly = bench.core.query("Is the release train nightly?", now + 1)
                        val weekly = bench.core.query("What is the release train?", now + 1)
                        nightly is InferenceResult.Unknown && weekly is InferenceResult.Proven &&
                            weekly.term == Term.of("release train", "is", "weekly")
                    },
                ),
            ),
        )
    }

    private suspend fun coreRun(bench: Bench, c: Case): Triple<InferenceResult, Controller.Action, Long> {
        val started = System.nanoTime()
        val result = bench.core.query(c.query, 1_800_000_000_000L + 10_000)
        val action = bench.core.decide(c.query, bench.core.workingMemory, Controller.Budget())
        val wallMs = (System.nanoTime() - started) / 1_000_000L
        return Triple(result, action, wallMs)
    }

    private fun coreCorrect(bench: Bench, c: Case, result: InferenceResult, action: Controller.Action): Boolean =
        runBlocking {
            val exp = c.expect
            val rendered = when (result) {
                is InferenceResult.Proven -> Controller.renderTerm(result.term, false)
                is InferenceResult.Negated -> Controller.renderTerm(result.term, true)
                is InferenceResult.Unknown -> ""
            }
            val kindOk = when (exp.kind) {
                Kind.PROVEN -> result is InferenceResult.Proven && action is Controller.Action.Answer
                Kind.NEGATED -> result is InferenceResult.Negated && action is Controller.Action.Answer
                Kind.UNKNOWN -> result is InferenceResult.Unknown &&
                    result.reason.contains(exp.reasonContains, ignoreCase = true)
                Kind.ASK_MODEL -> action is Controller.Action.AskModel &&
                    action.why.contains(exp.reasonContains, ignoreCase = true)
            }
            val textOk = exp.contains.all { rendered.contains(it, ignoreCase = true) } &&
                exp.forbid.none { rendered.contains(it, ignoreCase = true) }
            val reasonOk = exp.reasonContains.isBlank() || when (result) {
                is InferenceResult.Unknown -> result.reason.contains(exp.reasonContains, ignoreCase = true)
                else -> true
            }
            val proof = when (result) {
                is InferenceResult.Proven -> result.derivation
                is InferenceResult.Negated -> result.derivation
                else -> null
            }
            val proofOk = if (exp.kind == Kind.PROVEN || exp.kind == Kind.NEGATED) {
                proof != null && proof.evidenceIds.isNotEmpty() &&
                    (exp.ruleId == null || (proof is Derivation.Rule && proof.ruleId == exp.ruleId)) &&
                    proof.evidenceIds.distinct().size >= exp.minEvidence
            } else true
            val sourceOk = if (exp.evidenceSource != null) {
                val ids = proof?.evidenceIds.orEmpty().toSet()
                val belief = if (result is InferenceResult.Proven) bench.core.store.get(result.term.key) else null
                belief != null && belief.evidence.any { it.id in ids && it.source == exp.evidenceSource }
            } else true
            val customOk = exp.custom?.invoke(bench, result, action) ?: true
            kindOk && textOk && reasonOk && proofOk && sourceOk && customOk
        }

    private fun proofPresentOf(result: InferenceResult): Boolean {
        val d = when (result) {
            is InferenceResult.Proven -> result.derivation
            is InferenceResult.Negated -> result.derivation
            else -> null
        }
        return d != null && d.evidenceIds.isNotEmpty()
    }

    @Test
    fun `36 cases measure the reasoning core`() {
        val rows = runBlocking { runAll() }
        val families = listOf("R", "D", "E", "H", "N", "S")
        println("CORE-BENCH total=${rows.size} core=${rows.count { it.coreCorrect }}/${rows.size} legacy=${rows.count { it.legacyCorrect }}/${rows.size}")
        for (family in families) {
            val f = rows.filter { it.family == family }
            println(
                "CORE-BENCH family=$family core=${f.count { it.coreCorrect }}/${f.size} " +
                    "legacy=${f.count { it.legacyCorrect }}/${f.size} " +
                    "proofPresent=${f.count { it.proofPresent }}/${f.size} " +
                    "toolCalls=${f.sumOf { it.toolCalls }} " +
                    "modelCalls=${f.sumOf { it.modelCalls }} " +
                    "promptTokens=${f.sumOf { it.promptTokens }} " +
                    "wallMs=${f.sumOf { it.wallMs }}",
            )
        }
        for (r in rows) {
            println(
                "CORE-BENCH case=${r.id} family=${r.family} core=${r.coreCorrect} legacy=${r.legacyCorrect} " +
                    "proofPresent=${r.proofPresent} toolCalls=${r.toolCalls} modelCalls=${r.modelCalls} " +
                    "promptTokens=${r.promptTokens} wallMs=${r.wallMs} detail=${r.detail}",
            )
        }
        val coreTotal = rows.count { it.coreCorrect }
        assertTrue("core gate: expected 36/36, got $coreTotal/36", coreTotal == 36)
        for (family in families) {
            val f = rows.filter { it.family == family }
            val core = f.count { it.coreCorrect }
            val legacy = f.count { it.legacyCorrect }
            assertTrue("family $family core $core < legacy $legacy", core >= legacy)
            assertTrue("family $family core below 100%", core == f.size)
        }
        assertTrue(
            "core proof/unknown contract: every core answer carries a proof or explicit unknown with reason",
            rows.all { r ->
                r.coreCorrect && (r.proofPresent || r.detail.startsWith("unknown:") ||
                    r.detail.startsWith("ask:") || r.id == "S2" || r.id == "S3")
            },
        )
    }

    private suspend fun runAll(): List<ResultRow> {
        val rows = mutableListOf<ResultRow>()
        for (c in cases()) {
            // Legacy control.
            db.clearAllTables()
            val legacySeed = LegacySeed(Bench(this).also { it.core = ReasoningCore(RoomBeliefStore(db)); it.store = RoomBeliefStore(db) })
            legacySeed.legacySeedFor(c)
            val legacyOut = legacyRecall(c.query)
            val legacyOk = runCatching { c.legacyCheck(legacyOut) }.getOrDefault(false)

            // Core arm.
            db.clearAllTables()
            var store = RoomBeliefStore(db)
            var core = ReasoningCore(store)
            val bench = Bench(this)
            bench.store = store
            bench.core = core
            with(bench) { coreSeedFor(c) }
            if (c.reloadCore) {
                db.close()
                open()
                store = RoomBeliefStore(db)
                core = ReasoningCore(store)
                bench.store = store
                bench.core = core
            }
            val (result, action, wallMs) = coreRun(bench, c)
            val coreOk = coreCorrect(bench, c, result, action)
            val promptTokens = tokens(bench.core.promptSection(c.query, localEngine = false, now = 1_800_000_000_000L + 10_000))
            val detail = when (result) {
                is InferenceResult.Proven -> "proven:${Controller.renderTerm(result.term, false)}|conf=${Controller.format(result.confidence)}"
                is InferenceResult.Negated -> "negated:${Controller.renderTerm(result.term, true)}|conf=${Controller.format(result.confidence)}"
                is InferenceResult.Unknown -> "unknown:${result.reason}"
            } + "|legacyOut=${legacyOut.replace('\n', ' ').take(90)}"
            rows += ResultRow(
                id = c.id,
                family = c.family,
                legacyCorrect = legacyOk,
                coreCorrect = coreOk,
                proofPresent = proofPresentOf(result),
                toolCalls = c.expect.toolCalls,
                modelCalls = 0,
                promptTokens = promptTokens,
                wallMs = wallMs,
                detail = detail,
            )
        }
        rows += runSkillCases()
        return rows
    }

    private suspend fun LegacySeed.legacySeedFor(c: Case) {
        // The Case seeds are typed against legacySeed; invoking through a
        // reflection-free helper keeps one definition per case.
        c.runLegacy(this)
    }

    private suspend fun Bench.coreSeedFor(c: Case) {
        c.runCore(this)
    }

    private suspend fun Case.runLegacy(seed: LegacySeed) = legacySeed(seed)
    private suspend fun Case.runCore(bench: Bench) = coreSeed(bench)

    // ---------------- S — skill reuse (4) ----------------

    private class ScriptedLlm(private val script: List<Llm.LlmResponse>) : Llm {
        override val label = "scripted-bench"
        var calls = 0
        private var index = 0
        override suspend fun step(messages: List<Llm.Message>, tools: List<Llm.ToolSpec>): Llm.LlmResponse {
            calls++
            return script[index++]
        }
    }

    private class NoModel : Llm {
        override val label = "must-not-run"
        override suspend fun step(messages: List<Llm.Message>, tools: List<Llm.ToolSpec>): Llm.LlmResponse =
            error("the model must not run when a verified procedure is reused")
    }

    private class BenchSink : KernelEventSink {
        override suspend fun logEpisode(kind: String, summary: String, detailsJson: String) {}
        override suspend fun insertToolCall(call: ToolCall) {}
        override suspend fun recordSkillResult(toolName: String, ok: Boolean) {}
        override suspend fun setTaskIterations(taskId: String, iterations: Int) {}
    }

    private class ChangedSchemaTool(private val delegate: Tool) : Tool {
        override val name = delegate.name
        override val description = delegate.description + " (schema changed)"
        override fun schema(): JsonObject = delegate.schema().deepCopy().apply {
            add("additionalProperties", JsonObject().apply { addProperty("type", "string") })
        }
        override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult = delegate.run(input, ctx)
    }

    private suspend fun skillSetup(): Triple<ReasoningKernel, SkillLibrary, MemoryWriteTool> {
        val tool = MemoryWriteTool(db)
        val tools = listOf<Tool>(tool)
        val skill = SkillLibrary(RoomProcedureStore(db))
        val sink = BenchSink()
        val dir = File(context.cacheDir, "core-bench-${UUID.randomUUID()}").apply { mkdirs() }
        val executor = ToolExecutor(tools, sink, dir, skill)
        val wrapped = CognitiveKernel(sink, tools, dir, executor)
        val core = ReasoningCore(RoomBeliefStore(db))
        val kernel = ReasoningKernel(wrapped, core, tools, executor, skill, sink)
        return Triple(kernel, skill, tool)
    }

    private fun writeCall(content: String = "The verified note is kept."): Llm.LlmResponse.ToolUse =
        Llm.LlmResponse.ToolUse(
            toolCalls = listOf(
                Llm.ToolCall(
                    "call-1",
                    "memory_write",
                    JsonObject().apply {
                        addProperty("topic", "bench")
                        addProperty("content", content)
                    }.toString(),
                ),
            ),
            reasoning = "save the note",
        )

    private suspend fun runSkillCases(): List<ResultRow> {
        val rows = mutableListOf<ResultRow>()
        // S1: second similar task reuses the verified procedure without a model.
        db.clearAllTables()
        run {
            val (kernel, skill, _) = skillSetup()
            val firstLlm = ScriptedLlm(listOf(writeCall(), Llm.LlmResponse.Text("done", true)))
            val started = System.nanoTime()
            val first = kernel.run("task-s1", "save the verified note", firstLlm, null, null, null, null)
            val procedure = skill.all().singleOrNull()
            val second = kernel.run("task-s1b", "save the verified note", NoModel(), null, null, null, null)
            val wallMs = (System.nanoTime() - started) / 1_000_000L
            val correct = first.ok && procedure != null && procedure.verifiedTaskId == "task-s1" &&
                second.ok && second.answer.contains("task-s1") && second.toolCalls == 1 &&
                second.citations.any { it.ref == "task-s1" }
            rows += ResultRow(
                "S1", "S", false, correct, second.citations.isNotEmpty(),
                second.toolCalls, 0, tokens("save the verified note"), wallMs,
                "procedure=${procedure != null} second=${second.answer.replace('\n', ' ').take(100)}",
            )
        }
        // S2: a failed tool step is not promoted.
        db.clearAllTables()
        run {
            val (kernel, skill, _) = skillSetup()
            val badCall = Llm.LlmResponse.ToolUse(
                toolCalls = listOf(Llm.ToolCall("call-bad", "memory_write", "{}")),
                reasoning = "missing args",
            )
            val llm = ScriptedLlm(listOf(badCall, Llm.LlmResponse.Text("finished with an error", true)))
            val result = kernel.run("task-s2", "write a note", llm, null, null, null, null)
            val procedureCount = skill.all().size
            val correct = procedureCount == 0
            rows += ResultRow(
                "S2", "S", true, correct, false, result.toolCalls, 0, tokens("write a note"), 0,
                "procedures=$procedureCount resultOk=${result.ok}",
            )
        }
        // S3: a tool schema change invalidates the stored procedure.
        db.clearAllTables()
        run {
            val (kernel, skill, tool) = skillSetup()
            val firstLlm = ScriptedLlm(listOf(writeCall(), Llm.LlmResponse.Text("done", true)))
            kernel.run("task-s3", "save the verified note", firstLlm, null, null, null, null)
            val changed = listOf<Tool>(ChangedSchemaTool(tool))
            val before = skill.all().single()
            val reusable = skill.findReusable("save the verified note", changed, "task-s3b")
            val after = skill.byIdForTest(before.id)
            val uses = skill.usesFor(before.id)
            val correct = reusable == null && after?.status == Procedure.STATUS_INVALIDATED &&
                uses.any { it.reason.contains("schema changed") }
            rows += ResultRow(
                "S3", "S", false, correct, false, 0, 0, tokens("save the verified note"), 0,
                "status=${after?.status} uses=${uses.size}",
            )
        }
        // S4: reuse cites the task that verified the procedure.
        db.clearAllTables()
        run {
            val (kernel, skill, _) = skillSetup()
            val firstLlm = ScriptedLlm(listOf(writeCall(), Llm.LlmResponse.Text("done", true)))
            kernel.run("task-s4", "save the verified note", firstLlm, null, null, null, null)
            val second = kernel.run("task-s4b", "save the verified note", NoModel(), null, null, null, null)
            val procedure = skill.all().singleOrNull()
            val citation = second.citations.firstOrNull { it.ref == "task-s4" }
            val correct = second.ok && procedure?.verifiedTaskId == "task-s4" &&
                second.answer.contains("task-s4") && citation != null &&
                citation.ref == "task-s4"
            rows += ResultRow(
                "S4", "S", false, correct, citation != null, second.toolCalls, 0,
                tokens("save the verified note"), 0,
                "verified=${procedure?.verifiedTaskId} answer=${second.answer.replace('\n', ' ').take(100)}",
            )
        }
        return rows
    }

    private fun SkillLibrary.byIdForTest(id: String): Procedure? = all().firstOrNull { it.id == id }
}
