package host.vorv.kernel

import host.vorv.llm.Llm

/**
 * The repeated-call breaker, and the one correction it gives first.
 *
 * The phone showed: "I stopped because I called 'file_read' with the same
 * input 5 times in a row." That is an honest report of a stuck model, but it
 * is also a dead end: the model was never told it was looping, so it had no
 * chance to do something else. A model that gets ONE correction — plainly
 * told what it did, and asked to change its input or its approach — very
 * often continues and finishes the job.
 *
 * So the rule is now:
 *  - the SAME call repeated [maxIdentical] times in a row is NOT executed;
 *    the model is told, and the task continues;
 *  - if it then repeats THAT call in a later round (so it has seen the
 *    correction and ignored it), the task stops and asks the owner.
 *
 * It lives outside [CognitiveKernel.run] because that method is already at
 * the JVM's 64 KB method-size limit (the compiler refuses to write a bigger
 * one), and every line added there pushes it over.
 */
class RepeatBreaker(private val maxIdentical: Int = CognitiveKernel.MAX_IDENTICAL_CALLS) {

    /** What the breaker says about one tool call. */
    sealed interface Verdict {
        /** The call may run. */
        data object Run : Verdict

        /**
         * The call must NOT run: it repeated itself. The model is told, and
         * the task carries on. [signature] is the repeated call.
         */
        data class Correct(val signature: String, val toolName: String, val times: Int) : Verdict

        /**
         * The model repeated the very call it was told to stop repeating, in
         * a later round. The task is stuck and stops.
         */
        data class Stop(val signature: String, val toolName: String, val times: Int) : Verdict
    }

    private var lastSignature: String? = null
    private var identicalCalls = 0
    private var correctedSignature: String? = null
    private var correctedAtIteration = -1

    /**
     * The correction to put in the conversation, in plain words.
     *
     * It says what happened, says that nothing was executed, and says what
     * to do instead. It does not scold and it does not blame the owner.
     */
    fun correctionMessage(toolName: String, times: Int): String = buildString {
        appendLine("CORRECTION: you called '$toolName' with the same input $times times in a row. " +
            "Nothing was executed for the repeated call, because repeating it cannot change the result.")
        appendLine("Do NOT call '$toolName' with the same input again. Change the input, use a different " +
            "tool, or work in smaller steps — and say in plain words what you are doing differently.")
    }

    /** The tool result that stands in for the call that was not executed. */
    fun refusalMessage(times: Int): String =
        "This call was not executed: it repeated an identical call $times times in a row. " +
            "Change the input or use another tool."

    /**
     * Judges one tool call.
     *
     * [iteration] is the round the call arrived in: a repeat WITHIN the same
     * round is the model repeating itself in one answer, and is still the
     * first offence. A repeat in a LATER round is the model ignoring the
     * correction it was given.
     */
    fun judge(toolName: String, arguments: String, iteration: Int): Verdict {
        val signature = toolName + "\u0000" + arguments
        if (signature == correctedSignature && correctedAtIteration != iteration) {
            return Verdict.Stop(signature, toolName, maxIdentical)
        }
        if (signature == lastSignature) {
            identicalCalls++
        } else {
            lastSignature = signature
            identicalCalls = 1
        }
        if (identicalCalls >= maxIdentical) {
            correctedSignature = signature
            correctedAtIteration = iteration
            identicalCalls = 0
            lastSignature = null
            return Verdict.Correct(signature, toolName, maxIdentical)
        }
        return Verdict.Run
    }

    /** The message the owner sees when the model is finally stopped. */
    fun stopMessage(toolName: String): String =
        "I stopped because I called '$toolName' with the same input $maxIdentical times in a row, and " +
            "repeated it again after I asked it to try a different way. I may be stuck. Do you want me to " +
            "continue, or should I try a different way?"
}

/**
 * The tool result that stands in for a call the breaker refused, in the
 * shape a provider expects for a tool message.
 */
internal fun refusedToolMessage(toolCallId: String, refusal: String): Llm.Message =
    Llm.Message(
        "tool",
        com.google.gson.JsonObject().apply {
            addProperty("error", refusal)
        }.toString(),
        toolCallId = toolCallId,
    )
