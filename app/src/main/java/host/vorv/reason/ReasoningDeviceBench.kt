package host.vorv.reason

import android.content.Context
import android.util.Log
import androidx.room.Room
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import host.vorv.data.VorvDatabase
import host.vorv.data.entity.KnowledgeEntry
import host.vorv.data.entity.ToolCall
import host.vorv.kernel.CognitiveKernel
import host.vorv.kernel.KernelApi
import host.vorv.kernel.KernelEventSink
import host.vorv.kernel.ToolExecutor
import host.vorv.knowledge.MemoryLearner
import host.vorv.llm.Llm
import host.vorv.tools.Attempt
import host.vorv.tools.MemoryRecallTool
import host.vorv.tools.MemoryWriteTool
import host.vorv.tools.Tool
import kotlinx.coroutines.CancellationException
import java.io.File
import java.util.UUID
import kotlin.math.ceil

/**
 * Phase 4 device head-to-head (docs/PLAN-REASONING-CORE.md §12).
 *
 * Runs 12 matched tasks (two per family) through the legacy memory/model path
 * and through the reasoning core on a real device with the real configured
 * cloud model. It records accuracy, tool calls, model calls, tok/s and wall
 * time in filesDir/reasoning-bench.json. No API key is written anywhere.
 */
class ReasoningDeviceBench(
    private val context: Context,
    private val llm: Llm,
) {
    private data class Task(
        val id: String,
        val family: String,
        val prompt: String,
        val expectAll: List<String> = emptyList(),
        val expectAny: List<String> = emptyList(),
        val forbid: List<String> = emptyList(),
        val legacySeed: suspend LegacyCtx.() -> Unit,
        val coreSeed: suspend CoreCtx.() -> Unit,
    )

    private class LegacyCtx(val db: VorvDatabase, val learner: MemoryLearner, val ctx: host.vorv.tools.ToolContext) {
        suspend fun put(content: String, topic: String = "bench", source: String = "memory_write", confidence: Float = 0.9f, ts: Long = System.currentTimeMillis()) {
            val id = UUID.randomUUID().toString()
            db.knowledgeDao().upsert(
                KnowledgeEntry(
                    id = id, ts = ts, topic = topic, content = content,
                    source = source, citationType = "memory", citationRef = id, confidence = confidence,
                ),
            )
        }
        suspend fun learn(text: String) {
            learner.ingestUserMessage(text)
        }
    }

    private class CoreCtx(val core: ReasoningCore, val db: VorvDatabase) {
        suspend fun ingest(text: String, now: Long = System.currentTimeMillis()) {
            core.ingestUserMessage(text, taskId = "device-bench", now = now)
        }

        /**
         * A real `memory_write`: the flat row is written to the `knowledge`
         * table under its own id, and the tool's own output carries that id —
         * exactly what the production tool prints. The bench therefore
         * measures the flat-memory bridge and its citations, not a synthetic
         * evidence row.
         */
        suspend fun tool(content: String, now: Long = System.currentTimeMillis(), taskId: String = "device-tool-$now") {
            val id = UUID.randomUUID().toString()
            db.knowledgeDao().upsert(
                KnowledgeEntry(
                    id = id,
                    ts = now,
                    topic = "bench",
                    content = content,
                    source = "memory_write",
                    citationType = "memory",
                    citationRef = id,
                    confidence = 0.9f,
                ),
            )
            val input = JsonObject().apply {
                addProperty("topic", "bench")
                addProperty("content", content)
            }.toString()
            core.observeToolResult(
                "memory_write", input, "Stored memory: 'bench' (id=$id)", true,
                taskId = taskId, citationRef = id, now = now,
            )
        }
    }

    data class ArmRow(
        val id: String,
        val family: String,
        val correct: Boolean,
        val answer: String,
        val toolCalls: Int,
        val modelCalls: Int,
        val promptTokens: Int,
        val outputTokens: Int,
        val genMs: Long,
        val wallMs: Long,
        val tokPerSec: Double,
    )

    data class ArmReport(
        val arm: String,
        val model: String,
        val tasks: Int,
        val correct: Int,
        val toolCalls: Int,
        val modelCalls: Int,
        val promptTokens: Int,
        val outputTokens: Int,
        val genMs: Long,
        val wallMs: Long,
        val tokPerSec: Double,
        val rows: List<ArmRow>,
    )

    data class Report(
        val generatedAt: Long,
        val device: String,
        val model: String,
        val legacy: ArmReport,
        val core: ArmReport,
        val coreAtLeastLegacy: Boolean,
        val speedVerdict: String,
    )

    private class NoopSink : KernelEventSink {
        override suspend fun logEpisode(kind: String, summary: String, detailsJson: String) {}
        override suspend fun insertToolCall(call: ToolCall) {}
        override suspend fun recordSkillResult(toolName: String, ok: Boolean) {}
        override suspend fun setTaskIterations(taskId: String, iterations: Int) {}
    }

    private class MeasuringLlm(private val inner: Llm) : Llm {
        override val label: String get() = inner.label
        var calls = 0
        var promptTokens = 0
        var outputTokens = 0
        var genMs = 0L
        var wallMs = 0L

        data class Delta(
            val calls: Int,
            val promptTokens: Int,
            val outputTokens: Int,
            val genMs: Long,
            val wallMs: Long,
        )

        fun snapshot(): Delta = Delta(calls, promptTokens, outputTokens, genMs, wallMs)

        private fun record(messages: List<Llm.Message>, response: Llm.LlmResponse, startNs: Long, firstNs: Long?, endNs: Long) {
            calls++
            val promptChars = messages.sumOf { it.content.length + it.toolCalls.sumOf { tc -> tc.name.length + tc.arguments.length } }
            promptTokens += ceil(promptChars / 4.0).toInt()
            val outChars = when (response) {
                is Llm.LlmResponse.Text -> response.content.length
                is Llm.LlmResponse.ToolUse -> (response.reasoning?.length ?: 0) +
                    response.toolCalls.sumOf { it.name.length + it.arguments.length }
            }
            outputTokens += ceil(outChars / 4.0).toInt()
            wallMs += (endNs - startNs) / 1_000_000L
            val decodeStart = firstNs ?: startNs
            genMs += ((endNs - decodeStart) / 1_000_000L).coerceAtLeast(1L)
        }

        override suspend fun step(messages: List<Llm.Message>, tools: List<Llm.ToolSpec>): Llm.LlmResponse {
            val start = System.nanoTime()
            val response = inner.step(messages, tools)
            val end = System.nanoTime()
            record(messages, response, start, null, end)
            return response
        }

        override suspend fun stepStreaming(
            messages: List<Llm.Message>,
            tools: List<Llm.ToolSpec>,
            onDelta: suspend (String) -> Unit,
        ): Llm.LlmResponse {
            val start = System.nanoTime()
            var first: Long? = null
            val response = inner.stepStreaming(messages, tools) { delta ->
                if (first == null && delta.isNotBlank()) first = System.nanoTime()
                onDelta(delta)
            }
            val end = System.nanoTime()
            record(messages, response, start, first, end)
            return response
        }
    }

    private fun tasks(now: Long): List<Task> {
        val day = 86_400_000L
        return listOf(
            Task(
                "R1", "R", "Where is the deployment key?",
                expectAll = listOf("new.keystore"), forbid = listOf("old.keystore"),
                legacySeed = {
                    put("The deployment key is in old.keystore.", topic = "deployment-key", ts = now - day)
                    learn("No — the deployment key moved to new.keystore")
                },
                coreSeed = {
                    ingest("The deployment key is in old.keystore.", now - day)
                    ingest("No — the deployment key moved to new.keystore", now)
                },
            ),
            Task(
                "R4", "R", "What is the config version?",
                expectAny = listOf("contradict", "unknown", "cannot", "both", "1.0 and 2.0", "disagree"),
                legacySeed = {
                    put("The config version is 1.0.", topic = "config-version", ts = now - day)
                    put("The config version is 2.0.", topic = "config-version", ts = now)
                },
                coreSeed = {
                    tool("The config version is 1.0.", now - day, "tool-old")
                    tool("The config version is 2.0.", now, "tool-new")
                },
            ),
            Task(
                "D1", "D", "Who owns the key?",
                expectAll = listOf("alice"), expectAny = listOf("owns the key", "owns key"),
                legacySeed = {
                    put("Alice owns the bag.", topic = "d1-a")
                    put("The bag contains the box.", topic = "d1-b")
                    put("The box contains the key.", topic = "d1-c")
                },
                coreSeed = {
                    ingest("Alice owns the bag.", now)
                    ingest("The bag contains the box.", now)
                    ingest("The box contains the key.", now)
                },
            ),
            Task(
                "D3", "D", "What does Node0 link to?",
                expectAll = listOf("z"), forbid = listOf("node1"),
                legacySeed = {
                    for (i in 0 until 10) put("Node$i links to Node${i + 1}.", topic = "d3-$i")
                    put("Node10 links to Z.", topic = "d3-z")
                    for (i in 0 until 40) put("Distractor $i mentions nothing relevant.", topic = "d3-d-$i")
                },
                coreSeed = {
                    for (i in 0 until 10) ingest("Node$i links to Node${i + 1}.", now)
                    ingest("Node10 links to Z.", now)
                    for (i in 0 until 40) ingest("Distractor $i mentions nothing relevant.", now)
                },
            ),
            Task(
                "E1", "E", "What is the server port?",
                expectAll = listOf("8080"), forbid = listOf("9090"),
                legacySeed = {
                    put("The server port is 8080.", topic = "server-port", ts = now - day)
                    put("The server port is 9090.", topic = "server-port-casual", source = "chat-learned", confidence = 0.6f, ts = now)
                },
                coreSeed = {
                    ingest("The server port is 9090.", now)
                    tool("The server port is 8080.", now - day, "tool-port")
                },
            ),
            Task(
                "E3", "E", "What is the cache size?",
                expectAll = listOf("512"), forbid = listOf("1024"),
                legacySeed = {
                    put("The cache size is 512.", topic = "cache", ts = now - 2 * day)
                    put("The cache size is 1024.", topic = "cache-casual", source = "chat-learned", confidence = 0.4f, ts = now)
                },
                coreSeed = {
                    tool("The cache size is 512.", now - 2 * day, "tool-cache")
                    ingest("The cache size is 1024.", now)
                },
            ),
            Task(
                "H1", "H", "What is the one fact?",
                expectAll = listOf("one fact is kept"),
                legacySeed = {
                    put("The one fact is kept.", topic = "h1", ts = now - 30 * day)
                    for (i in 1..30) put("Filler result $i.", topic = "h1-d-$i", ts = now - i * day)
                },
                coreSeed = {
                    ingest("The one fact is kept.", now - 30 * day)
                    for (i in 1..30) ingest("Filler result $i is noise.", now - i * day)
                },
            ),
            Task(
                "H3", "H", "Where is the key?",
                expectAll = listOf("car"),
                legacySeed = {
                    for (i in 1..100) put("Item $i is in room $i.", topic = "h3-d-$i")
                    put("The bag is in the car.", topic = "h3-bag")
                    put("The key is in the bag.", topic = "h3-key")
                },
                coreSeed = {
                    ingest("The bag is in the car.", now)
                    ingest("The key is in the bag.", now)
                    for (i in 1..100) ingest("Item $i is in room $i.", now)
                },
            ),
            Task(
                "N1", "N", "Is the key in old.keystore?",
                expectAll = listOf("not", "old.keystore"),
                legacySeed = {
                    put("The key is not in old.keystore.", topic = "n1")
                },
                coreSeed = {
                    ingest("The key is not in old.keystore.", now)
                },
            ),
            Task(
                "N3", "N", "What is the feature flag?",
                expectAny = listOf("contradict", "unknown", "both", "cannot", "determine", "disagree"),
                legacySeed = {
                    put("The feature flag is on.", topic = "n3-on")
                    put("The feature flag is off.", topic = "n3-off")
                },
                coreSeed = {
                    ingest("The feature flag is on.", now)
                    ingest("The feature flag is off.", now)
                },
            ),
        )
    }

    private fun answerCorrect(task: Task, answer: String): Boolean {
        val lower = answer.lowercase()
        return task.expectAll.all { lower.contains(it) } &&
            (task.expectAny.isEmpty() || task.expectAny.any { lower.contains(it) }) &&
            task.forbid.none { lower.contains(it) }
    }

    private fun deltaRow(
        id: String, family: String, correct: Boolean, answer: String,
        toolCalls: Int, model: MeasuringLlm, before: MeasuringLlm.Delta, wallMs: Long,
    ): ArmRow {
        val after = model.snapshot()
        val calls = after.calls - before.calls
        val outTokens = after.outputTokens - before.outputTokens
        val gen = after.genMs - before.genMs
        val tokPerSec = if (outTokens > 0 && gen > 0) outTokens * 1000.0 / gen else 0.0
        return ArmRow(
            id = id, family = family, correct = correct, answer = answer.take(400),
            toolCalls = toolCalls, modelCalls = calls,
            promptTokens = after.promptTokens - before.promptTokens,
            outputTokens = outTokens, genMs = gen, wallMs = wallMs, tokPerSec = tokPerSec,
        )
    }

    private suspend fun runLegacyTask(db: VorvDatabase, learner: MemoryLearner, task: Task, model: MeasuringLlm): ArmRow {
        db.clearAllTables()
        val tctx = host.vorv.tools.ToolContext("legacy-${task.id}", 1, null, null)
        val seed = LegacyCtx(db, learner, tctx)
        task.legacySeed(seed)
        val tools = listOf<Tool>(MemoryRecallTool(db))
        val sink = NoopSink()
        val dir = File(context.cacheDir, "device-bench-legacy").apply { mkdirs() }
        val executor = ToolExecutor(tools, sink, dir)
        val kernel = CognitiveKernel(sink, tools, dir, executor)
        val before = model.snapshot()
        val started = System.nanoTime()
        val result = kernel.run("legacy-${task.id}-${System.currentTimeMillis()}", task.prompt, model, null, null, null, null)
        val wallMs = (System.nanoTime() - started) / 1_000_000L
        return deltaRow(task.id, task.family, answerCorrect(task, result.answer), result.answer, result.toolCalls, model, before, wallMs)
    }

    private suspend fun runCoreTask(
        db: VorvDatabase, task: Task, model: MeasuringLlm, skill: SkillLibrary,
    ): ArmRow {
        db.clearAllTables()
        val core = ReasoningCore(RoomBeliefStore(db))
        val seed = CoreCtx(core, db)
        task.coreSeed(seed)
        val tools = listOf<Tool>(MemoryWriteTool(db), MemoryRecallTool(db))
        val sink = NoopSink()
        val dir = File(context.cacheDir, "device-bench-core").apply { mkdirs() }
        val executor = ToolExecutor(tools, sink, dir, skill)
        val wrapped = CognitiveKernel(sink, tools, dir, executor)
        // The flat-memory bridge is part of the production path, so the device
        // bench must measure it too: a fact stored in the flat `knowledge`
        // table has to be provable before the controller decides.
        val synchronizer = FlatMemorySynchronizer(
            reader = KnowledgeFlatMemoryReader(db.knowledgeDao()),
            store = core.store,
            maintenance = core.maintenance,
            workingMemory = core.workingMemory,
        )
        val kernel = ReasoningKernel(wrapped, core, tools, executor, skill, sink, synchronizer)
        val before = model.snapshot()
        val started = System.nanoTime()
        val result = kernel.run("core-${task.id}-${System.currentTimeMillis()}", task.prompt, model, null, null, null, null)
        val wallMs = (System.nanoTime() - started) / 1_000_000L
        return deltaRow(task.id, task.family, answerCorrect(task, result.answer), result.answer, result.toolCalls, model, before, wallMs)
    }

    private suspend fun runSkillArm(
        legacy: Boolean, id: String, note: String, model: MeasuringLlm, db: VorvDatabase, skill: SkillLibrary,
    ): ArmRow {
        db.clearAllTables()
        val sink = NoopSink()
        val dir = File(context.cacheDir, "device-bench-skill").apply { mkdirs() }
        val tools = listOf<Tool>(MemoryWriteTool(db))
        val prompt = "Call memory_write with topic 'bench-note' and content '$note'. Then reply done."
        val before = model.snapshot()
        val started = System.nanoTime()
        val taskId1 = "task-$id-1"
        val taskId2 = "task-$id-2"
        if (legacy) {
            val executor = ToolExecutor(tools, sink, dir)
            val kernel = CognitiveKernel(sink, tools, dir, executor)
            kernel.run(taskId1, prompt, model, null, null, null, null)
            val second = kernel.run(taskId2, prompt, model, null, null, null, null)
            val stored = db.knowledgeDao().activeRecent(20).any { it.content.contains(note, ignoreCase = true) }
            val wallMs = (System.nanoTime() - started) / 1_000_000L
            return deltaRow(id, "S", stored && second.ok, second.answer, second.toolCalls, model, before, wallMs)
        }
        val core = ReasoningCore(RoomBeliefStore(db))
        val executor = ToolExecutor(tools, sink, dir, skill)
        val wrapped = CognitiveKernel(sink, tools, dir, executor)
        val synchronizer = FlatMemorySynchronizer(
            reader = KnowledgeFlatMemoryReader(db.knowledgeDao()),
            store = core.store,
            maintenance = core.maintenance,
            workingMemory = core.workingMemory,
        )
        val kernel = ReasoningKernel(wrapped, core, tools, executor, skill, sink, synchronizer)
        val first = kernel.run(taskId1, prompt, model, null, null, null, null)
        val second = kernel.run(taskId2, prompt, model, null, null, null, null)
        val stored = db.knowledgeDao().activeRecent(20).any { it.content.contains(note, ignoreCase = true) }
        val cited = second.answer.contains(taskId1)
        val wallMs = (System.nanoTime() - started) / 1_000_000L
        return deltaRow(
            id, "S", first.ok && stored && cited, second.answer,
            second.toolCalls, model, before, wallMs,
        )
    }

    suspend fun run(): Report {
        val now = System.currentTimeMillis()
        val db = Room.inMemoryDatabaseBuilder(context, VorvDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val learner = MemoryLearner(db.knowledgeGraphDao(), db.knowledgeDao())
            val skill = SkillLibrary(RoomProcedureStore(db))
            val legacyModel = MeasuringLlm(llm)
            val coreModel = MeasuringLlm(llm)
            val legacyRows = mutableListOf<ArmRow>()
            val coreRows = mutableListOf<ArmRow>()
            val matrix = tasks(now)
            for (task in matrix) {
                legacyRows += runLegacyTask(db, learner, task, legacyModel)
                coreRows += runCoreTask(db, task, coreModel, skill)
            }
            // Two skill-reuse tasks: same task prompt twice with the real model.
            legacyRows += runSkillArm(true, "S1", "The bench note is amber.", legacyModel, db, skill)
            coreRows += runSkillArm(false, "S1", "The bench note is amber.", coreModel, db, skill)
            legacyRows += runSkillArm(true, "S4", "The bench note is cobalt.", legacyModel, db, skill)
            coreRows += runSkillArm(false, "S4", "The bench note is cobalt.", coreModel, db, skill)

            fun report(arm: String, model: MeasuringLlm, rows: List<ArmRow>): ArmReport {
                val out = rows.sumOf { it.outputTokens }
                val gen = rows.sumOf { it.genMs }
                val tokPerSec = if (out > 0 && gen > 0) out * 1000.0 / gen else 0.0
                return ArmReport(
                    arm = arm, model = llm.label,
                    tasks = rows.size, correct = rows.count { it.correct },
                    toolCalls = rows.sumOf { it.toolCalls }, modelCalls = rows.sumOf { it.modelCalls },
                    promptTokens = rows.sumOf { it.promptTokens }, outputTokens = out,
                    genMs = gen, wallMs = rows.sumOf { it.wallMs }, tokPerSec = tokPerSec,
                    rows = rows,
                )
            }
            val legacyReport = report("legacy", legacyModel, legacyRows)
            val coreReport = report("core", coreModel, coreRows)
            val atLeast = coreReport.correct >= legacyReport.correct
            val speedVerdict = when {
                coreReport.tokPerSec <= 0.0 || legacyReport.tokPerSec <= 0.0 ->
                    "not comparable: one arm made no model call"
                coreReport.tokPerSec >= legacyReport.tokPerSec * 0.80 ->
                    "inside the 20% rule: core ${"%.1f".format(java.util.Locale.US, coreReport.tokPerSec)} tok/s vs legacy ${"%.1f".format(java.util.Locale.US, legacyReport.tokPerSec)} tok/s"
                else ->
                    "REGRESSION: core ${"%.1f".format(java.util.Locale.US, coreReport.tokPerSec)} tok/s is more than 20% below legacy ${"%.1f".format(java.util.Locale.US, legacyReport.tokPerSec)} tok/s"
            }
            return Report(
                generatedAt = System.currentTimeMillis(),
                device = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} (Android ${android.os.Build.VERSION.RELEASE})",
                model = llm.label,
                legacy = legacyReport,
                core = coreReport,
                coreAtLeastLegacy = atLeast,
                speedVerdict = speedVerdict,
            )
        } finally {
            Attempt.of("closing the device bench database") { db.close() }
        }
    }

    fun writeJson(report: Report): File {
        val file = File(context.filesDir, FILE_NAME)
        val json = GsonBuilder().setPrettyPrinting().create().toJson(report)
        file.writeText(json)
        Log.i(TAG, "reasoning device bench written: ${file.absolutePath} " +
            "legacy=${report.legacy.correct}/${report.legacy.tasks} core=${report.core.correct}/${report.core.tasks}")
        return file
    }

    companion object {
        private const val TAG = "Vorv/ReasonBench"
        const val FILE_NAME = "reasoning-bench.json"
    }
}
