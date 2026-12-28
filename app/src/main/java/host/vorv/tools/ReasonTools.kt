package host.vorv.tools

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import host.vorv.reason.Controller
import host.vorv.reason.EvidenceSource
import host.vorv.reason.InferenceResult
import host.vorv.reason.ReasoningCore
import host.vorv.reason.Term

/**
 * Belief tools for the reasoning core. The model's own assertions are recorded
 * as MODEL proposals (quarantined weight 0.2); they never become an answer
 * without corroboration from a user or a verified tool result.
 */
class BeliefAssertTool(
    private val core: ReasoningCore,
    private val now: () -> Long = System::currentTimeMillis,
) : Tool {
    override val name = "belief_assert"
    override val description =
        "Record a subject-relation-object proposal in the belief store. A model proposal is " +
            "quarantined at weight 0.2 and does not become a fact without corroboration."

    override fun schema() = JsonObject().apply {
        addProperty("type", "object")
        add("properties", JsonObject().apply {
            add("subject", JsonObject().apply { addProperty("type", "string") })
            add("relation", JsonObject().apply {
                addProperty("type", "string")
                addProperty("description", "e.g. located-in, owns, contains, is, is-a")
            })
            add("object", JsonObject().apply { addProperty("type", "string") })
            add("negated", JsonObject().apply { addProperty("type", "boolean") })
        })
        add("required", JsonArray().apply { add("subject"); add("relation"); add("object") })
    }

    override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult {
        val started = System.currentTimeMillis()
        val subject = input.get("subject")?.takeIf { !it.isJsonNull }?.asString?.trim().orEmpty()
        val relation = input.get("relation")?.takeIf { !it.isJsonNull }?.asString?.trim().orEmpty()
        val obj = input.get("object")?.takeIf { !it.isJsonNull }?.asString?.trim().orEmpty()
        if (subject.isEmpty() || relation.isEmpty() || obj.isEmpty()) {
            return fail("subject, relation and object are required", started)
        }
        val negated = input.get("negated")?.takeIf { !it.isJsonNull }?.asBoolean ?: false
        val term = Term.of(subject, relation, obj)
        val belief = core.assert(
            term = term,
            source = EvidenceSource.MODEL,
            negated = negated,
            taskId = ctx.taskId,
            citationType = "memory",
            citationRef = "task:${ctx.taskId}",
            weight = EvidenceSource.MODEL.weight,
            at = now(),
        )
        val row = belief.evidence.lastOrNull()
        val state = if (belief.truth.total <= 0.0) {
            "quarantined (no non-model source yet)"
        } else {
            "confidence ${Controller.format(belief.truth.confidence)}"
        }
        return ToolResult(
            ok = true,
            output = "Recorded model proposal for ${term.key} (${if (negated) "negated" else "positive"}), " +
                "weight ${EvidenceSource.MODEL.weight}; $state; evidence ${row?.id ?: "unknown"}",
            durationMs = System.currentTimeMillis() - started,
            citation = row?.let { Citation("memory", it.id, "belief evidence #${it.id.take(8)}") },
        )
    }

    private fun fail(message: String, started: Long) = ToolResult(
        ok = false, output = "", error = message, stderr = message,
        durationMs = System.currentTimeMillis() - started,
    )
}

class BeliefQueryTool(
    private val core: ReasoningCore,
    private val synchronizer: host.vorv.reason.FlatMemorySynchronizer? = null,
    private val now: () -> Long = System::currentTimeMillis,
) : Tool {
    override val name = "belief_query"
    override val description =
        "Answer a factual question only from stored beliefs and derivations. Returns the proof " +
            "and evidence ids, or Unknown with the reason. Never guesses."

    override fun schema() = JsonObject().apply {
        addProperty("type", "object")
        add("properties", JsonObject().apply {
            add("question", JsonObject().apply {
                addProperty("type", "string")
                addProperty("description", "Plain question, e.g. 'Where is the spare key?'")
            })
        })
        add("required", JsonArray().apply { add("question") })
    }

    override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult {
        val started = System.currentTimeMillis()
        val question = input.get("question")?.takeIf { !it.isJsonNull }?.asString?.trim().orEmpty()
        if (question.isEmpty()) {
            return ToolResult(
                ok = false, output = "", error = "question is required", stderr = "question is required",
                durationMs = System.currentTimeMillis() - started,
            )
        }
        // A fact stored in flat memory but never imported must still be
        // provable here: refresh the bridge before answering.
        synchronizer?.let { sync ->
            try {
                sync.sync()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                // The bridge is best effort: answer from what the truth layer
                // already holds rather than failing the query.
            }
        }
        val result = core.query(question, now())
        return when (result) {
            is InferenceResult.Proven -> {
                val ids = result.derivation.evidenceIds.distinct()
                val refs = core.citationRefsOf(ids)
                val proof = when (val d = result.derivation) {
                    is host.vorv.reason.Derivation.Rule -> "rule ${d.ruleId} (${d.premises.size} premises)"
                    is host.vorv.reason.Derivation.Fact -> "stored belief"
                    else -> "unknown"
                }
                ToolResult(
                    ok = true,
                    output = "Answer: ${Controller.renderTerm(result.term, false)} " +
                        "confidence ${Controller.format(result.confidence)}; proof: $proof; " +
                        "evidence: ${ids.joinToString(", ")}",
                    durationMs = System.currentTimeMillis() - started,
                    citation = refs.firstOrNull()?.let { Citation("memory", it, "belief evidence #${it.take(8)}") },
                )
            }

            is InferenceResult.Negated -> {
                val ids = result.derivation.evidenceIds.distinct()
                val refs = core.citationRefsOf(ids)
                ToolResult(
                    ok = true,
                    output = "Answer: ${Controller.renderTerm(result.term, true)} " +
                        "confidence ${Controller.format(result.confidence)}; evidence: ${ids.joinToString(", ")}",
                    durationMs = System.currentTimeMillis() - started,
                    citation = refs.firstOrNull()?.let { Citation("memory", it, "belief evidence #${it.take(8)}") },
                )
            }

            is InferenceResult.Unknown -> ToolResult(
                ok = true,
                output = "Unknown: ${result.reason}",
                durationMs = System.currentTimeMillis() - started,
            )
        }
    }
}

class BeliefRetractTool(
    private val core: ReasoningCore,
    private val now: () -> Long = System::currentTimeMillis,
) : Tool {
    override val name = "belief_retract"
    override val description =
        "Retract one evidence row or all evidence for a stored belief. History stays visible, " +
            "but retracted evidence no longer supports an answer."

    override fun schema() = JsonObject().apply {
        addProperty("type", "object")
        add("properties", JsonObject().apply {
            add("subject", JsonObject().apply { addProperty("type", "string") })
            add("relation", JsonObject().apply { addProperty("type", "string") })
            add("object", JsonObject().apply { addProperty("type", "string") })
            add("evidence_id", JsonObject().apply {
                addProperty("type", "string")
                addProperty("description", "Optional single evidence id; omit to retract all evidence for the belief.")
            })
        })
        add("required", JsonArray().apply { add("subject"); add("relation"); add("object") })
    }

    override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult {
        val started = System.currentTimeMillis()
        val subject = input.get("subject")?.takeIf { !it.isJsonNull }?.asString?.trim().orEmpty()
        val relation = input.get("relation")?.takeIf { !it.isJsonNull }?.asString?.trim().orEmpty()
        val obj = input.get("object")?.takeIf { !it.isJsonNull }?.asString?.trim().orEmpty()
        if (subject.isEmpty() || relation.isEmpty() || obj.isEmpty()) {
            return ToolResult(
                ok = false, output = "", error = "subject, relation and object are required",
                stderr = "subject, relation and object are required",
                durationMs = System.currentTimeMillis() - started,
            )
        }
        val term = Term.of(subject, relation, obj)
        val existing = core.store.get(term.key)
            ?: return ToolResult(
                ok = false, output = "", error = "No belief exists for ${term.key}",
                stderr = "No belief exists for ${term.key}",
                durationMs = System.currentTimeMillis() - started,
            )
        val evidenceId = input.get("evidence_id")?.takeIf { !it.isJsonNull }?.asString?.trim().orEmpty()
        val updated = if (evidenceId.isNotEmpty()) {
            if (existing.evidence.none { it.id == evidenceId }) {
                return ToolResult(
                    ok = false, output = "", error = "No evidence '$evidenceId' on ${term.key}",
                    stderr = "No evidence '$evidenceId' on ${term.key}",
                    durationMs = System.currentTimeMillis() - started,
                )
            }
            core.retract(term, evidenceId, now())
        } else {
            core.maintenance.retractAll(term.key, now())
        }
        val active = updated?.activeEvidence()?.size ?: 0
        managementAfterUpdate(core, updated)
        return ToolResult(
            ok = true,
            output = "Retracted evidence on ${term.key}; active evidence now $active; " +
                "confidence ${Controller.format(updated?.truth?.confidence ?: 0.0)}",
            durationMs = System.currentTimeMillis() - started,
        )
    }

    private fun managementAfterUpdate(core: ReasoningCore, updated: host.vorv.reason.Belief?) {
        if (updated != null && updated.salience > 0f) {
            core.workingMemory.touch(updated.term, now())
        }
    }
}
