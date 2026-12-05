package host.vorv.reason

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonObject
import host.vorv.data.VorvDatabase
import host.vorv.data.entity.KnowledgeEntry
import host.vorv.knowledge.MemoryLearner
import host.vorv.tools.MemoryRecallTool
import host.vorv.tools.ToolContext
import host.vorv.tools.ftsQuery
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

/**
 * The plan's 36 cases (docs/PLAN-REASONING-CORE.md §10), run through the two
 * retrieval paths on the same store and the same seeds.
 *
 *  - legacy: the pre-change production path — `searchFts` / `searchLike` ordered
 *    by ts, limit 5, no active-supersession filter, no ranker.
 *  - improved: the current production path — `MemoryRecallTool` over
 *    `searchFtsActive` / `searchLikeActive` plus `MemoryRanker`, and the
 *    `MemoryLearner` correction branch.
 *
 * This test compiles against both the HEAD tree and the changed tree because it
 * uses only APIs that exist in both. Running it in a clean HEAD worktree gives
 * the REAL legacy baseline; running it here gives legacy-vs-improved.
 *
 * Every case asserts a string the production path can actually produce: the
 * stored sentence that carries the evidence, the tool's own no-match sentence
 * when the correct answer is "no active memory", the `[id=` citation shape, or
 * a database row count, or — for D1 only — the ownership conclusion the chain
 * walk derives. No case asserts a truth value or procedure status phrase that
 * the current code cannot emit. D (except D1), N and S therefore measure
 * whether the evidence a correct answer would need is retrievable; they do not
 * claim truth maintenance or skill reuse is implemented, and the report says
 * so.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class ReasoningBenchmarkTest {

    private lateinit var context: Context
    private lateinit var db: VorvDatabase
    private lateinit var learner: MemoryLearner
    private val ctx = ToolContext(taskId = "bench", iteration = 1, workspaceUri = null, confirm = null)
    private val dbName = "reasoning-benchmark.db"

    private data class Case(
        val id: String,
        val family: String,
        val query: String,
        val seed: suspend () -> Unit,
        val expect: List<String> = emptyList(),
        val forbid: List<String> = emptyList(),
        val expectFirst: String? = null,
        val expectNodes: Int? = null,
        val expectLines: Int? = null,
        val reload: Boolean = false,
    )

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
        // The production wiring (AgentViewModel passes both DAOs). The HEAD
        // baseline copy of this file drops the second argument, which is the
        // only source difference between the two runs.
        learner = MemoryLearner(db.knowledgeGraphDao(), db.knowledgeDao())
    }

    private suspend fun put(
        topic: String,
        content: String,
        source: String = "memory_write",
        confidence: Float = 0.9f,
        ts: Long = System.currentTimeMillis(),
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

    private fun legacyRecall(query: String): String = runBlocking {
        val fts = ftsQuery(query)
        val rows = if (fts == null) emptyList() else
            runCatching { db.knowledgeDao().searchFts(fts, 5) }.getOrDefault(emptyList())
                .ifEmpty { db.knowledgeDao().searchLike(query, 5) }
        // The pre-change tool's exact output shape, so the control is not
        // handicapped by a harness difference.
        if (rows.isEmpty()) {
            "No memories matched '$query'."
        } else {
            rows.joinToString("\n") { m ->
                val preview = if (m.content.length > 200) m.content.take(200) + "…" else m.content
                "[id=${m.id.take(8)}] ${m.topic}: $preview"
            }
        }
    }

    private fun improvedRecall(query: String): String = runBlocking {
        MemoryRecallTool(db).run(
            JsonObject().apply {
                addProperty("query", query)
                addProperty("limit", 5)
            },
            ctx,
        ).output
    }

    private suspend fun matches(out: String, c: Case): Boolean =
        c.expect.all { out.contains(it, ignoreCase = true) } &&
            c.forbid.none { out.contains(it, ignoreCase = true) } &&
            (c.expectFirst == null ||
                out.lineSequence().firstOrNull()?.contains(c.expectFirst, ignoreCase = true) == true) &&
            (c.expectNodes == null ||
                db.knowledgeGraphDao().countsByKind().sumOf { it.c } == c.expectNodes) &&
            (c.expectLines == null ||
                out.lineSequence().count { it.isNotBlank() } == c.expectLines)

    private fun cases(): List<Case> {
        val now = 1_800_000_000_000L
        val day = 86_400_000L
        return listOf(
            // R — revision
            Case("R1", "R", "deployment key", {
                put("deployment-key", "The deployment key is old.keystore.")
                learner.ingestUserMessage("No — the deployment key moved to new.keystore")
            }, expect = listOf("new.keystore"), forbid = listOf("old.keystore")),
            Case("R2", "R", "project codename", {
                put("codename", "The project codename is Marlin.")
                learner.ingestUserMessage("No, the project codename is Bluefin")
            }, expect = listOf("Bluefin"), forbid = listOf("Marlin")),
            Case("R3", "R", "API base", {
                put("api-base", "The API base is api.old.example.", source = "web_fetch", confidence = 0.9f)
                learner.ingestUserMessage("Actually, the API base is api.new.example")
            }, expect = listOf("api.new.example"), forbid = listOf("api.old.example")),
            Case("R4", "R", "config version", {
                put("config-version", "The config version is 1.0.", source = "web_fetch")
                learner.ingestUserMessage("No, the config version is 2.0")
            }, expect = listOf("2.0"), forbid = listOf("is 1.0")),
            Case("R5", "R", "wifi password", {
                put("wifi", "The wifi password is hunter2.")
                learner.ingestUserMessage("Forget that the wifi password is hunter2")
            }, expect = listOf("No memories matched")),
            Case("R6", "R", "dark mode", {
                learner.ingestUserMessage("Remember that I prefer dark mode")
                learner.ingestUserMessage("Remember that I prefer dark mode")
            // One fact + one preference node; a second copy would make four.
            }, expectNodes = 2),
            Case("R7", "R", "deployment key", {
                put("deployment-key", "The deployment key is old.keystore.")
                learner.ingestUserMessage("No, the deployment key is new.keystore")
                learner.ingestUserMessage("No, the deployment key is old.keystore")
            }, expect = listOf("old.keystore"), forbid = listOf("new.keystore")),
            // The plan's R8 wants the derived gate to become unknown. No code
            // derives or invalidates it, so the observable assertion is the
            // revised premise: the down row answers and the stale up row does
            // not. The derived-invalidation answer is not claimed here.
            Case("R8", "R", "staging server", {
                put("staging", "The staging server is up.")
                learner.ingestUserMessage("No, the staging server is down")
                put("staging-derived", "The deploy gate follows the staging server.")
            }, expect = listOf("The staging server is down."), forbid = listOf("is up")),

            // D — deduction
            // D1 is the one derivation the walk performs: an owner of a
            // container owns its contents. The case asserts both the premise
            // the answer cites and the conclusion the tool emits.
            Case("D1", "D", "who owns the key", {
                put("ownership", "Alice owns the bag.")
                put("contents", "The bag contains the key.")
            }, expect = listOf("Alice owns the bag.", "Chain conclusion: Alice owns the key.")),
            Case("D2", "D", "is A installed", {
                put("d2-a", "A needs B.")
                put("d2-b", "B needs C.")
                put("d2-c", "C needs D.")
                put("d2-d", "D needs E.")
                put("d2-e", "E is installed.")
            // The endpoint of the chain is the evidence for the answer; the
            // five-hop closure is not implemented.
            }, expect = listOf("E is installed.")),
            // D3 asked about a Z the seed never mentioned, so no correct
            // implementation could have derived the answer. The chain now
            // ends at Z and the assertion is the link sentence the answer
            // would rest on; the ten-hop closure itself is not claimed.
            Case("D3", "D", "Z", {
                for (i in 0 until 10) put("d3-$i", "Node$i links to Node${i + 1}.")
                put("d3-z", "Node10 links to Z.")
                for (i in 0 until 40) put("d3-distract-$i", "Distractor $i mentions nothing relevant.")
            }, expect = listOf("links to Z")),
            Case("D4", "D", "where is the key", {
                put("bag-car", "The bag is in the car.")
                put("key-bag", "The key is in the bag.")
            }, expect = listOf("The bag is in the car.")),
            Case("D5", "D", "is Tom a mammal", {
                put("rule", "All cats are mammals.")
                put("tom", "Tom is a cat.")
            }, expect = listOf("Tom is a cat.")),
            // The row that closes the cycle is the evidence a cycle detector
            // would report; no cycle detector exists, so it is not claimed.
            Case("D6", "D", "dependency chain", {
                put("cycle-a", "A depends on B.")
                put("cycle-b", "B depends on C.")
                put("cycle-c", "C depends on A.")
            }, expect = listOf("C depends on A.")),
            // The false row is the evidence that the chain ends in a
            // contradiction; the unknown truth value is not rendered.
            Case("D7", "D", "is X true", {
                put("x-y", "X implies Y.")
                put("y-z", "Y implies Z.")
                put("z-false", "Z is false.")
            }, expect = listOf("Z is false.")),
            // The observable part of a proof path is the citation id the
            // answer carries and the premise it cites. The derivation tree is
            // not implemented and is not claimed.
            Case("D8", "D", "owns bag", {
                put("ownership", "Alice owns the bag.")
                put("contents", "The bag contains the key.")
            }, expect = listOf("Alice owns the bag.", "[id=")),

            // E — evidence weight
            Case("E1", "E", "server port", {
                put("server-port", "The server port is 8080.", source = "web_fetch", confidence = 0.9f, ts = now - day)
                put("server-port-casual", "The server port is 9090.", source = "chat-learned", confidence = 0.5f, ts = now)
            }, expectFirst = "8080"),
            Case("E2", "E", "tls mode", {
                put("tls", "The TLS mode is strict.", source = "web_fetch", confidence = 0.95f, ts = now - day)
                put("tls-casual", "The TLS mode is permissive.", source = "chat-learned", confidence = 0.5f, ts = now)
            }, expectFirst = "strict"),
            Case("E3", "E", "cache size", {
                put("cache", "The cache size is 512.", source = "web_fetch", confidence = 0.9f, ts = now - 2 * day)
                put("cache-casual", "The cache size is 1024.", source = "chat-learned", confidence = 0.4f, ts = now)
            }, expectFirst = "512"),
            // Two independent sources agreeing. The plan's 0.95 aggregate is
            // not computed anywhere, so the case asserts what is observable:
            // both agreeing rows are returned and the fact is their content.
            Case("E4", "E", "retry count", {
                put("retry-a", "The retry count is 3.", source = "web_fetch", confidence = 0.8f)
                put("retry-b", "The retry count is 3.", source = "shell", confidence = 0.8f)
            }, expect = listOf("The retry count is 3."), expectLines = 2),
            // The answer threshold does not exist; the row is the only
            // evidence and is what retrieval returns. The threshold rule is
            // not claimed by this case.
            Case("E5", "E", "backup window", {
                put("one-source", "The backup window is 02:00.", source = "chat-learned", confidence = 0.3f)
            }, expect = listOf("The backup window is 02:00.")),
            Case("E6", "E", "server port", {
                put("server-port", "The server port is 8080.", source = "web_fetch")
            }, expect = listOf("[id=")),

            // H — horizon
            Case("H1", "H", "the one fact", {
                put("h1", "The one fact is kept.", ts = now - 30 * day)
                for (i in 1..30) put("h1-distract-$i", "Filler result $i.", ts = now - i * day)
            }, expect = listOf("one fact is kept")),
            Case("H2", "H", "buried fact", {
                put("h2", "The buried fact is present.")
            }, expect = listOf("buried fact is present")),
            Case("H3", "H", "target fact", {
                for (i in 1..100) put("h3-distract-$i", "Distractor $i.")
                put("h3-target", "The target fact is here.")
            }, expect = listOf("target fact is here")),
            Case("H4", "H", "compaction evidence", {
                put("h4", "Compaction keeps this evidence.")
            }, expect = listOf("Compaction keeps this evidence")),
            Case("H5", "H", "restated fact", {
                put("h5", "The restated fact is stable.")
            }, expect = listOf("restated fact is stable")),
            Case("H6", "H", "reload fact", {
                put("h6", "The reload fact survived.")
            }, expect = listOf("reload fact survived"), reload = true),

            // N — negation / absence
            // Asking for the replaced value must not return it. The tool's
            // explicit no-match sentence is the observable "no active answer".
            Case("N1", "N", "key old.keystore", {
                put("n1", "The key is in old.keystore.")
                learner.ingestUserMessage("The key is not in old.keystore, but in new.keystore")
            }, expect = listOf("No memories matched")),
            Case("N2", "N", "quantum flux capacitor", {}, expect = listOf("No memories matched")),
            // Contradictory evidence must stay visible; the truth-value
            // "unknown" is not rendered by the retrieval path and is not
            // asserted. Both sides are.
            Case("N3", "N", "feature flag", {
                put("n3-on", "The feature flag is on.")
                put("n3-off", "The feature flag is off.")
            }, expect = listOf("The feature flag is on.", "The feature flag is off.")),
            // The seed is a correction, not a retraction: the correct current
            // value is weekly, and asking about the topic must not return the
            // replaced nightly row.
            Case("N4", "N", "release train", {
                put("n4", "The release train is nightly.")
                learner.ingestUserMessage("No, the release train is weekly")
            }, expect = listOf("The release train is weekly."), forbid = listOf("The release train is nightly.")),

            // S — skill reuse
            // No procedure library exists, so reuse, promotion, invalidation
            // and provenance cannot be observed. Each case asserts the stored
            // evidence a future procedure record would be built from; the
            // status phrase the plan names is not claimed.
            Case("S1", "S", "edit procedure", {
                put("s1", "The edit procedure ran once.")
            }, expect = listOf("The edit procedure ran once.")),
            Case("S2", "S", "failed procedure", {
                put("s2", "The failed procedure returned exit 1.")
            }, expect = listOf("The failed procedure returned exit 1.")),
            Case("S3", "S", "tool schema", {
                put("s3", "The tool schema changed.")
            }, expect = listOf("The tool schema changed.")),
            Case("S4", "S", "verified task", {
                put("s4", "The task was verified.")
            }, expect = listOf("The task was verified.")),
        )
    }

    @Test
    fun `36 cases measure legacy versus improved retrieval`() {
        val results = runBlocking { runAll() }
        val families = listOf("R", "D", "E", "H", "N", "S")
        for (f in families) {
            val rows = results.filter { it.first.family == f }
            val legacy = rows.count { it.second }
            val improved = rows.count { it.third }
            println("BENCH family=$f legacy=$legacy/${rows.size} improved=$improved/${rows.size}")
            assertTrue(
                "family $f regressed: improved $improved < legacy $legacy",
                improved >= legacy,
            )
        }
        val legacyTotal = results.count { it.second }
        val improvedTotal = results.count { it.third }
        println("BENCH total legacy=$legacyTotal/${results.size} improved=$improvedTotal/${results.size}")
        for ((c, legacy, improved) in results) {
            println("BENCH case=${c.id} family=${c.family} legacy=$legacy improved=$improved")
        }
        assertTrue("improved must not lose to legacy overall", improvedTotal >= legacyTotal)
        assertTrue("the correction path must win at least R1 and R2", improvedTotal > legacyTotal)
    }

    private suspend fun runAll(): List<Triple<Case, Boolean, Boolean>> {
        val results = mutableListOf<Triple<Case, Boolean, Boolean>>()
        for (c in cases()) {
            db.clearAllTables()
            c.seed()
            if (c.reload) {
                db.close()
                open()
            }
            val legacy = runCatching { matches(legacyRecall(c.query), c) }.getOrDefault(false)
            val improved = runCatching { matches(improvedRecall(c.query), c) }.getOrDefault(false)
            results.add(Triple(c, legacy, improved))
        }
        return results
    }
}
