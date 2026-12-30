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
 * 0.9.91: a CYCLING model is caught too. The old breaker only compared a
 * call with the one before it, so a model that alternated
 * `file_read(A) → file_read(B) → file_read(A) → …` never repeated the same
 * call twice IN A ROW and was never caught — it ran until the iteration cap,
 * doing nothing. A short window of recent calls is now watched for a
 * repeating cycle as well.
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
        data class Correct(
            val signature: String,
            val toolName: String,
            val times: Int,
            /** True when the model was going in circles instead of repeating one call. */
            val cycling: Boolean = false,
        ) : Verdict

        /**
         * The model repeated the very call it was told to stop repeating, in
         * a later round. The task is stuck and stops.
         */
        data class Stop(
            val signature: String,
            val toolName: String,
            val times: Int,
            /** True when the model was going in circles instead of repeating one call. */
            val cycling: Boolean = false,
        ) : Verdict
    }

    private var lastSignature: String? = null
    private var identicalCalls = 0
    private var correctedSignature: String? = null
    private var correctedAtIteration = -1

    /** True when the correction the model was given was about a CYCLE. */
    private var correctedWasCycling = false

    /** True once the breaker has said the task must stop. It stays said. */
    private var stopped = false

    /** True once the ONE correction has been given. It is never given twice. */
    private var correctionGiven = false

    /** What the breaker said when it stopped, so it says the same thing again. */
    private var stopSignature: String? = null
    private var stopToolName: String? = null
    private var stopTimes = 0
    private var stopCycling = false

    /** The last few calls, so a CYCLING model can be seen. */
    private val recent = ArrayDeque<String>()

    /** How many times each repeating pattern has been seen in a row. */
    private val cycleRuns = HashMap<Int, Int>()

    /**
     * The correction to put in the conversation, in plain words.
     *
     * It says what happened, says that nothing was executed, and says what
     * to do instead. It does not scold and it does not blame the owner.
     */
    fun correctionMessage(toolName: String, times: Int, cycling: Boolean = false): String = buildString {
        if (cycling) {
            appendLine("CORRECTION: you are going round in circles with '$toolName' — the same few " +
                "calls, over and over. Nothing was executed for the repeated call, because repeating " +
                "them cannot change the result.")
            appendLine("Do NOT keep cycling. Change the input, use a different tool, or work in " +
                "smaller steps — and say in plain words what you are doing differently.")
        } else {
            appendLine("CORRECTION: you called '$toolName' with the same input $times times in a row. " +
                "Nothing was executed for the repeated call, because repeating it cannot change the result.")
            appendLine("Do NOT call '$toolName' with the same input again. Change the input, use a different " +
                "tool, or work in smaller steps — and say in plain words what you are doing differently.")
        }
    }

    /** The tool result that stands in for the call that was not executed. */
    fun refusalMessage(times: Int, cycling: Boolean = false): String =
        if (cycling) {
            "This call was not executed: you are going round in circles with the same few calls. " +
                "Change the input or use another tool."
        } else {
            "This call was not executed: it repeated an identical call $times times in a row. " +
                "Change the input or use another tool."
        }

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
        if (stopped) {
            // The task is already over. Say the same thing every time, so the
            // model cannot talk the breaker back into running it again.
            return Verdict.Stop(
                stopSignature ?: signature,
                stopToolName ?: toolName,
                stopTimes,
                stopCycling,
            )
        }
        // The model repeated the very call it was told to stop repeating, in
        // a LATER round: it has seen the correction and ignored it.
        if (signature == correctedSignature && correctedAtIteration != iteration) {
            return stop(signature, toolName, maxIdentical, correctedWasCycling)
        }
        if (signature == lastSignature) {
            identicalCalls++
        } else {
            lastSignature = signature
            identicalCalls = 1
        }
        if (identicalCalls >= maxIdentical) {
            // One correction is the whole budget. A model that needs a second
            // one is not going to take it: it is stuck, and the task stops.
            if (correctionGiven) {
                return stop(signature, toolName, maxIdentical, correctedWasCycling)
            }
            giveCorrection(signature, toolName, iteration, cycling = false)
            return Verdict.Correct(signature, toolName, maxIdentical)
        }
        // 0.9.91: the cycling model. A,B,A,B,… never repeats a call twice in
        // a row, so the identical-call rule above never sees it.
        val cycling = noteCycle(signature)
        if (cycling) {
            if (correctionGiven) {
                // The model kept cycling after the correction: it is stuck.
                return stop(signature, toolName, maxIdentical, cycling = true)
            }
            giveCorrection(signature, toolName, iteration, cycling = true)
            return Verdict.Correct(signature, toolName, maxIdentical, cycling = true)
        }
        return Verdict.Run
    }

    /**
     * Records the ONE correction the model gets.
     *
     * The breaker never corrects twice: a model that has already been told,
     * plainly, that it is looping and has carried on is stuck, and the only
     * honest thing left is to stop and ask the owner.
     */
    private fun giveCorrection(
        signature: String,
        toolName: String,
        iteration: Int,
        cycling: Boolean,
    ) {
        correctionGiven = true
        correctedWasCycling = cycling
        correctedSignature = signature
        correctedAtIteration = iteration
        if (cycling) {
            // The circle is broken: the counter for it starts again.
            cycleRuns.clear()
        }
        identicalCalls = 0
        lastSignature = null
    }

    /** Stops the task, and remembers the stop so it is said the same way always. */
    private fun stop(
        signature: String,
        toolName: String,
        times: Int,
        cycling: Boolean,
    ): Verdict.Stop {
        stopped = true
        stopSignature = signature
        stopToolName = toolName
        stopTimes = times
        stopCycling = cycling
        return Verdict.Stop(signature, toolName, times, cycling)
    }

    /**
     * Watches the last few calls for a repeating pattern and returns true when
     * the model is going in circles.
     *
     * A pattern of [period] calls is "seen" when the last [period] calls are
     * the same as the [period] before them. Two periods are watched (two
     * calls alternating, three calls rotating): a longer cycle is rare, and a
     * short one is what actually happens.
     */
    private fun noteCycle(signature: String): Boolean {
        recent.addLast(signature)
        while (recent.size > MAX_WINDOW) recent.removeFirst()
        var cycling = false
        for (period in 2..MAX_CYCLE_PERIOD) {
            val runs = if (repeats(period)) (cycleRuns[period] ?: 0) + 1 else 0
            cycleRuns[period] = runs
            if (runs >= maxIdentical) cycling = true
        }
        return cycling
    }

    /** True when the last [period] calls equal the [period] calls before them. */
    private fun repeats(period: Int): Boolean {
        val size = recent.size
        if (size < period * 2) return false
        for (i in 0 until period) {
            if (recent[size - 1 - i] != recent[size - 1 - i - period]) return false
        }
        return true
    }

    /** The message the owner sees when the model is finally stopped. */
    fun stopMessage(toolName: String, cycling: Boolean = false): String =
        if (cycling) {
            "I stopped because I kept going round in circles with '$toolName' — the same few calls " +
                "over and over — and I had already asked it to try a different way. I may be stuck. " +
                "Do you want me to continue, or should I try a different way?"
        } else {
            "I stopped because I called '$toolName' with the same input $maxIdentical times in a row, and " +
                "repeated it again after I asked it to try a different way. I may be stuck. Do you want me to " +
                "continue, or should I try a different way?"
        }

    private companion object {
        /** How many recent calls are watched for a cycle. */
        const val MAX_WINDOW = 12

        /** The longest cycle that is watched (A,B,A,B / A,B,C,A,B,C). */
        const val MAX_CYCLE_PERIOD = 3
    }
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
