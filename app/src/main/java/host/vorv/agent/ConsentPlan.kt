package host.vorv.agent

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject

/**
 * The five lines the owner reads before he allows anything.
 *
 * docs/RULES.md, his words: "A raw command with yes/no is useless to him ...
 * before anything that changes his phone or his app, Vorv brings him a PLAN in
 * plain words: what it wants to do, why, what it touches, what could go wrong,
 * and how it will prove it worked."
 *
 * The MODEL writes these lines in its own tool call, in the `plan` object
 * ([schema] is the fragment every consent-gated tool publishes). They are never
 * assembled from the command or code text: a blank or missing line means the
 * action does not run at all ([host.vorv.tools.noPlanText]).
 */
data class ConsentPlan(
    val what: String,
    val why: String,
    val touches: String,
    val canGoWrong: String,
    val proof: String,
) {
    /** All five present. A blank line is a missing line. */
    val complete: Boolean
        get() = listOf(what, why, touches, canGoWrong, proof).none { it.isBlank() }

    /** Exactly the block the dialog shows, in this order, with these labels. */
    fun block(): String = listOf(
        "What I want to do: ${what.trim()}",
        "Why I want to do it: ${why.trim()}",
        "What it touches: ${touches.trim()}",
        "What can go wrong: ${canGoWrong.trim()}",
        "How I will prove it worked: ${proof.trim()}",
    ).joinToString("\n")

    /**
     * The plan as JSON, in the shape [parse] reads back.
     *
     * 0.9.93: a tool that delegates to another consent-gated tool has to hand
     * the plan over, not rebuild it. computer_run used to build a fresh
     * object with only `code` and `timeout_ms`, so python_exec asked the owner
     * for permission with no plan and refused the run.
     */
    fun toJson(): JsonObject = JsonObject().apply {
        addProperty(WHAT, what)
        addProperty(WHY, why)
        addProperty(TOUCHES, touches)
        addProperty(CAN_GO_WRONG, canGoWrong)
        addProperty(PROOF, proof)
    }

    companion object {
        const val FIELD = "plan"
        const val WHAT = "what"
        const val WHY = "why"
        const val TOUCHES = "touches"
        const val CAN_GO_WRONG = "can_go_wrong"

        /** The camelCase spelling of [CAN_GO_WRONG], accepted as the same line. */
        const val CAN_GO_WRONG_CAMEL = "canGoWrong"
        const val PROOF = "proof"

        /** The JSON-schema fragment a consent-gated tool adds to its input. */
        fun schema(): JsonObject = JsonObject().apply {
            addProperty("type", "object")
            addProperty(
                "description",
                "The plan the owner reads before he allows this action. Write it yourself, " +
                    "in plain English for a person who cannot read code. Every line is " +
                    "required: with a blank or missing line the action does NOT run.",
            )
            add("properties", JsonObject().apply {
                add(WHAT, line("What you want to do, in one sentence."))
                add(WHY, line("Why you want to do it, and what it gets the owner."))
                add(TOUCHES, line("What it touches: the folder, file, app or setting, by name."))
                add(CAN_GO_WRONG, line("What can go wrong, and what the owner loses if it does."))
                add(PROOF, line("How you will prove afterwards that it worked."))
            })
            add("required", JsonArray().apply {
                add(WHAT); add(WHY); add(TOUCHES); add(CAN_GO_WRONG); add(PROOF)
            })
        }

        private fun line(description: String) = JsonObject().apply {
            addProperty("type", "string")
            addProperty("description", description)
        }

        /** null when the field is missing, not an object, or any line is blank. */
        fun parse(element: JsonElement?): ConsentPlan? {
            val obj = element?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
            fun text(key: String) =
                obj.get(key)?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
            // 0.9.96: `can_go_wrong` is the only multi-word key in the plan, so
            // it is the one a model gets wrong. Every other key is a single
            // word and cannot be mis-spelled by casing; this one can, and a
            // model that wrote `canGoWrong` had its WHOLE plan thrown away
            // ("the permission request carried no plan") — which is what the
            // owner saw as "plan validation failing, Python execution
            // blocked". The camelCase spelling is accepted as the same line.
            val canGoWrong = text(CAN_GO_WRONG).ifBlank { text(CAN_GO_WRONG_CAMEL) }
            return ConsentPlan(
                what = text(WHAT),
                why = text(WHY),
                touches = text(TOUCHES),
                canGoWrong = canGoWrong,
                proof = text(PROOF),
            ).takeIf { it.complete }
        }
    }
}

/**
 * One permission question, ready for the dialog.
 *
 * [message] is ONLY the plan: the raw command, code or file list is [rawDetail]
 * and is folded away in the UI, so it is not the thing the owner is asked to
 * agree to. He can still open it when he wants it.
 */
data class ConsentRequest(
    val plan: ConsentPlan,
    val rawLabel: String,
    val rawDetail: String,
    val offerSessionGrant: Boolean = false,
) {
    val message: String get() = plan.block()
}
