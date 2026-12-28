package host.vorv.reason

import com.google.gson.JsonParser
import java.util.Locale

/**
 * The real agent-facing core (docs/PLAN-REASONING-CORE.md §1–§8).
 * Ingest user statements, corrections and tool results into beliefs; answer
 * factual questions through the controller when local proof is strong enough;
 * otherwise hand the model a bounded evidence section and ask it.
 */
class ReasoningCore(
    val store: BeliefStore = InMemoryBeliefStore(),
    val workingMemory: WorkingMemory = WorkingMemory(),
) {
    val maintenance: TruthMaintenance = TruthMaintenance(store)
    val engine: InferenceEngine = InferenceEngine(store)
    val controller: Controller = Controller(engine)

    fun assert(
        term: Term,
        source: EvidenceSource,
        negated: Boolean = false,
        taskId: String? = null,
        citationType: String = "memory",
        citationRef: String? = null,
        weight: Double = source.weight,
        at: Long = System.currentTimeMillis(),
    ): Belief {
        val updated = maintenance.append(
            term = term,
            source = source,
            negated = negated,
            weight = weight,
            taskId = taskId,
            citationType = citationType,
            citationRef = citationRef,
            at = at,
        )
        workingMemory.remember(term, salience = updated.salience, at = at)
        return updated
    }

    /** Ingest a user message. Returns beliefs changed by statements/corrections. */
    fun ingestUserMessage(
        text: String,
        taskId: String? = null,
        now: Long = System.currentTimeMillis(),
        citationRef: String? = null,
    ): List<Belief> {
        // Explicit forgetting retires the named belief's evidence; history stays
        // in the store, but the belief becomes unknown (docs/PLAN-REASONING-CORE.md §4.1/§10 R5).
        val forget = FORGET_LEAD.matchEntire(text.trim())
        if (forget != null) {
            val targetText = forget.groupValues[1].trim()
            val statements = Extract.userMessage(targetText).statements
            val changed = mutableListOf<Belief>()
            for (statement in statements) {
                val matches = store.all().filter { existing ->
                    existing.activeEvidence().isNotEmpty() &&
                        existing.term.subject == statement.term.subject &&
                        compatibleRelations(existing.term.relation, statement.term.relation) &&
                        (existing.term.objectValue == statement.term.objectValue ||
                            existing.term.subject == statement.term.subject &&
                            existing.term.relation == statement.term.relation)
                }
                for (old in matches) {
                    val updated = maintenance.retractAll(old.term.key, now) ?: old
                    changed += updated
                }
            }
            return changed
        }
        val extraction = Extract.userMessage(text)
        if (extraction.question != null) return emptyList()
        val source = if (extraction.isCorrection) EvidenceSource.CORRECTION else EvidenceSource.USER
        val changed = mutableListOf<Belief>()
        for (statement in extraction.statements) {
            if (extraction.isCorrection && !statement.negated) {
                val conflicting = store.all().filter { existing ->
                    existing.term.subject == statement.term.subject &&
                        compatibleRelations(existing.term.relation, statement.term.relation) &&
                        existing.term.objectValue != statement.term.objectValue &&
                        existing.truth.positive > 0.0
                }
                for (old in conflicting) {
                    changed += assert(
                        term = old.term,
                        source = EvidenceSource.CORRECTION,
                        negated = true,
                        taskId = taskId,
                        citationType = old.citationType(),
                        citationRef = old.citationRef(),
                        weight = EvidenceSource.CORRECTION.weight,
                        at = now,
                    )
                }
            }
            changed += assert(
                term = statement.term,
                source = source,
                negated = statement.negated,
                taskId = taskId,
                citationType = "memory",
                citationRef = citationRef,
                weight = source.weight,
                at = now,
            )
        }
        return changed
    }

    fun retract(term: Term, evidenceId: String, now: Long = System.currentTimeMillis()): Belief? {
        val updated = maintenance.retract(term.key, evidenceId, now)
        return updated
    }

    /**
     * The reference a reader can open for an evidence id.
     *
     * An evidence id is an internal row id; the flat memory row it came from
     * is what a citation chip can resolve. Evidence that has no flat row (a
     * user message, a correction) keeps its own id, because there is nothing
     * else to point at.
     */
    fun citationRefOf(evidenceId: String): String? {
        for (belief in store.all()) {
            for (evidence in belief.evidence) {
                if (evidence.id != evidenceId) continue
                return evidence.citationRef ?: evidence.id
            }
        }
        return null
    }

    /** The openable references for a proof's evidence, in order, no repeats. */
    fun citationRefsOf(evidenceIds: List<String>): List<String> =
        evidenceIds.distinct().mapNotNull { citationRefOf(it) }

    fun query(question: String, now: Long = System.currentTimeMillis()): InferenceResult {
        val atom = Extract.question(question)
            ?: return InferenceResult.Unknown("not a factual question")
        val result = engine.solve(atom, now)
        when (result) {
            is InferenceResult.Proven -> workingMemory.touch(result.term, now)
            is InferenceResult.Negated -> workingMemory.touch(result.term, now)
            is InferenceResult.Unknown -> Unit
        }
        return result
    }

    fun decide(goal: String, workingMemory: WorkingMemory, budget: Controller.Budget): Controller.Action =
        controller.decide(goal, workingMemory, budget)

    /**
     * Observe a completed tool call. A successful memory_write content is
     * extracted as tool-sourced evidence (weight 0.9), not as a model guess.
     */
    fun observeToolResult(
        toolName: String,
        inputJson: String,
        output: String,
        ok: Boolean,
        taskId: String? = null,
        citationRef: String? = null,
        now: Long = System.currentTimeMillis(),
    ): List<Belief> {
        if (!ok) return emptyList()
        if (toolName != "memory_write" && toolName != "memory_update") return emptyList()
        val content = extractContent(inputJson) ?: return emptyList()
        val extraction = Extract.userMessage(content)
        if (extraction.statements.isEmpty()) return emptyList()
        // The memory id in the tool's own output is the flat row the fact was
        // written to; the caller's citationRef may be the tool-call id, which
        // points at nothing a reader can open. Prefer the row id.
        val ref = Regex("id=([A-Za-z0-9_-]+)").find(output)?.groupValues?.get(1) ?: citationRef
        val changed = mutableListOf<Belief>()
        for (statement in extraction.statements) {
            // A memory_write made in the same task that merely echoes the
            // user's own sentence is not independent tool verification; counting
            // it as 0.9 tool evidence would let one correction lose to a dup.
            val existing = store.get(statement.term.key)
            val echoedFromSameTask = existing != null && existing.activeEvidence().any {
                it.taskId != null && it.taskId == taskId &&
                    it.source in setOf(EvidenceSource.USER, EvidenceSource.CORRECTION) &&
                    it.negated == statement.negated
            }
            if (echoedFromSameTask) continue
            // The flat-memory bridge may have imported this very row already
            // (it runs before the controller decides, this observation runs
            // after the task). The same row cited twice is one piece of
            // evidence, not two.
            if (ref != null && existing != null && existing.activeEvidence().any {
                it.citationRef == ref && it.negated == statement.negated
            }) continue
            changed += assert(
                term = statement.term,
                source = EvidenceSource.TOOL,
                negated = statement.negated,
                taskId = taskId,
                citationType = "memory",
                citationRef = ref,
                weight = EvidenceSource.TOOL.weight,
                at = now,
            )
        }
        return changed
    }

    private fun extractContent(inputJson: String): String? = try {
        val root = JsonParser.parseString(inputJson)
        if (!root.isJsonObject) return null
        val obj = root.asJsonObject
        val direct = obj.get("content")?.takeIf { !it.isJsonNull }?.asString
        direct ?: obj.get("text")?.takeIf { !it.isJsonNull }?.asString
    } catch (_: Exception) {
        null
    }

    /** Beliefs in working memory, ranked for the current user message. */
    fun activeBeliefs(
        query: String,
        now: Long = System.currentTimeMillis(),
        limit: Int = 12,
    ): List<Belief> =
        workingMemory.ranked(query, now)
            .mapNotNull { store.get(it.key) }
            .take(limit)

    /** Bounded evidence section appended to the real model prompt. */
    fun promptSection(
        message: String,
        localEngine: Boolean = false,
        now: Long = System.currentTimeMillis(),
    ): String = ReasoningPrompt.section(this, message, localEngine, now)

    private fun compatibleRelations(a: String, b: String): Boolean {
        if (a == b) return true
        val locationGroup = setOf("located-in", "is-in", "in", "lives-in")
        return a in locationGroup && b in locationGroup
    }

    private fun Belief.citationType(): String = "memory"

    private companion object {
        val FORGET_LEAD = Regex("^(?:please\\s+)?forget(?:\\s+that)?\\s+(.+)$", RegexOption.IGNORE_CASE)
    }
}

/** Formats active beliefs with evidence for the model prompt within a budget. */
object ReasoningPrompt {
    fun section(
        core: ReasoningCore,
        query: String,
        localEngine: Boolean = false,
        now: Long = System.currentTimeMillis(),
    ): String {
        val limit = if (localEngine) 8 else 16
        val budget = if (localEngine) 550 else 1800
        val beliefs = core.activeBeliefs(query, now, limit = limit)
        if (beliefs.isEmpty()) return ""
        val header = "[Reasoning core — beliefs with evidence; confidence decides what is known]\n"
        val lines = mutableListOf<String>()
        var used = header.length
        var fullTruncation = false
        var truncated = false
        for (belief in beliefs) {
            val active = belief.activeEvidence()
            if (active.isEmpty()) continue
            val first = active.first()
            val state = when {
                belief.truth.isContradictory && kotlin.math.abs(belief.truth.frequency - 0.5) < 1e-9 -> "contradicted"
                belief.negated -> "negated"
                else -> "holds"
            }
            val line = "- ${Controller.renderTerm(belief.term, belief.negated)} " +
                "confidence ${String.format(Locale.US, "%.2f", belief.truth.confidence)}, $state, " +
                "evidence ${first.id.take(8)} (${first.source.id} ${String.format(Locale.US, "%.1f", first.weight)})"
            if (used + line.length + 1 > budget) {
                truncated = true
                if (lines.isEmpty()) {
                    lines += "- ${Controller.renderTerm(belief.term, belief.negated)} " +
                        "confidence ${String.format(Locale.US, "%.2f", belief.truth.confidence)}, " +
                        "evidence ${first.id.take(8)}"
                    used = header.length + lines[0].length + 1
                }
                break
            }
            lines += line
            used += line.length + 1
            if (lines.size < beliefs.size) fullTruncation = true else fullTruncation = false
        }
        if (lines.isEmpty()) return ""
        val marker = "…(truncated; full evidence stays in the belief store)"
        val sb = StringBuilder()
        sb.append(header.trimEnd())
        for (line in lines) {
            sb.append('\n').append(line)
        }
        if (truncated) {
            val full = (sb.toString() + "\n" + marker)
            if (full.length <= 600) {
                sb.append('\n').append(marker)
            }
        }
        // Never exceed the local cap even with a single very long line.
        val text = sb.toString()
        return if (text.length <= budget + 50) text else text.take(budget.coerceAtMost(550))
    }
}
