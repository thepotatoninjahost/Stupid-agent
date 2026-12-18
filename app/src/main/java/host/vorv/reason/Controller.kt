package host.vorv.reason

import java.util.Locale

/** Deterministic controller policy (docs/PLAN-REASONING-CORE.md §6). */
class Controller(private val engine: InferenceEngine) {

    data class Budget(
        val modelCalls: Int = 0,
        val toolCalls: Int = 0,
        val inferenceMs: Long = 0,
    )

    sealed class Action {
        data class Answer(
            val text: String,
            val term: Term,
            val confidence: Double,
            val derivation: Derivation,
        ) : Action()

        data class AskModel(
            val prompt: String,
            val why: String,
        ) : Action()

        data class CallTool(
            val tool: String,
            val args: Map<String, String> = emptyMap(),
            val why: String = "",
        ) : Action()

        data class Stop(val reason: String) : Action()
    }

    fun decide(goal: String, workingMemory: WorkingMemory, budget: Budget): Action {
        if (budget.modelCalls >= MAX_MODEL_CALLS) {
            return Action.Stop("budget exhausted: model calls ${budget.modelCalls}/$MAX_MODEL_CALLS")
        }
        if (budget.toolCalls >= MAX_TOOL_CALLS) {
            return Action.Stop("budget exhausted: tool calls ${budget.toolCalls}/$MAX_TOOL_CALLS")
        }
        if (budget.inferenceMs >= MAX_INFERENCE_MS) {
            return Action.Stop("budget exhausted: inference time ${budget.inferenceMs}/$MAX_INFERENCE_MS ms")
        }
        val atom = Extract.question(goal)
            ?: return Action.AskModel(goal, "not a factual question; the model handles language and planning")
        val result = engine.solve(atom)
        return when (result) {
            is InferenceResult.Proven -> {
                if (result.confidence >= Truth.ANSWER_THRESHOLD) {
                    Action.Answer(
                        text = capitalize(renderTerm(result.term, false)),
                        term = result.term,
                        confidence = result.confidence,
                        derivation = result.derivation,
                    )
                } else {
                    Action.AskModel(
                        goal,
                        "belief confidence ${format(result.confidence)} is below answer threshold ${Truth.ANSWER_THRESHOLD}",
                    )
                }
            }

            is InferenceResult.Negated -> {
                if (result.confidence >= Truth.ANSWER_THRESHOLD) {
                    Action.Answer(
                        text = capitalize(renderTerm(result.term, true)),
                        term = result.term,
                        confidence = result.confidence,
                        derivation = result.derivation,
                    )
                } else {
                    Action.AskModel(
                        goal,
                        "negation confidence ${format(result.confidence)} is below answer threshold ${Truth.ANSWER_THRESHOLD}",
                    )
                }
            }

            is InferenceResult.Unknown -> {
                if (result.reason.startsWith("contradictory")) {
                    Action.Stop(result.reason)
                } else {
                    Action.AskModel(goal, "no proof: ${result.reason}")
                }
            }
        }
    }

    companion object {
        const val MAX_MODEL_CALLS = 20
        const val MAX_TOOL_CALLS = 40
        const val MAX_INFERENCE_MS = 5000L

        fun renderTerm(term: Term, negated: Boolean = false): String {
            val subject = term.subject
            val obj = term.objectValue
            val rel = term.relation
            if (negated) {
                return when (rel) {
                    "located-in" -> "${subject} is not in the $obj."
                    "is" -> "${subject} is not $obj."
                    "owns" -> "${subject} does not own the $obj."
                    "contains" -> "${subject} does not contain the $obj."
                    "is-a" -> "${subject} is not a $obj."
                    "part-of" -> "${subject} is not part of the $obj."
                    "needs" -> "${subject} does not need the $obj."
                    "links-to" -> "${subject} does not link to the $obj."
                    else -> "It is not true that ${term.subject} ${rel.replace('-', ' ')} $obj."
                }
            }
            return when (rel) {
                "located-in" -> "${subject} is in the $obj."
                "is" -> "${subject} is $obj."
                "owns" -> "${subject} owns the $obj."
                "contains" -> "${subject} contains the $obj."
                "is-a" -> "${subject} is a $obj."
                "part-of" -> "${subject} is part of the $obj."
                "needs" -> "${subject} needs the $obj."
                "links-to" -> "${subject} links to the $obj."
                else -> "${subject} ${rel.replace('-', ' ')} $obj."
            }
        }

        fun format(value: Double): String = String.format(Locale.US, "%.2f", value)

        private fun capitalize(raw: String): String =
            raw.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.US) else it.toString() }
    }
}
