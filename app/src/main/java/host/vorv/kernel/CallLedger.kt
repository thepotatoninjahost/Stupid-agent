package host.vorv.kernel

/**
 * The task's stuck-detection ledger.
 *
 * It lives in its own file because [CognitiveKernel.run] is already at the
 * JVM's 64 KB method-size limit, and this bookkeeping does not fit there.
 *
 * What it counts:
 *
 *  - a call that RAN and failed, and
 *  - a call that could not run at all: an unknown tool, invalid arguments, or
 *    a tool whose per-task budget was already used up.
 *
 * The old code counted only the first kind. So a model that repeated a
 * rejected call forever — the same unknown tool, the same broken arguments —
 * was never caught by the failed-signature guard, and the task ran until the
 * iteration cap. The second kind is now counted with the same rule, and the
 * counter is per SIGNATURE, so a successful call in between does not erase
 * it: a model that keeps being refused for the same input is stuck, whether
 * or not it also managed to run something else.
 */
class CallLedger(
    private val maxFailedSignature: Int = CognitiveKernel.MAX_FAILED_SIGNATURE,
    private val maxRejectedTool: Int = CognitiveKernel.MAX_REJECTED_TOOL_CALLS,
) {

    private val failed = HashMap<String, Int>()

    /** The same count, but for a TOOL rather than one exact call. */
    private val failedTools = HashMap<String, Int>()

    /** The last signature rejected for each tool, so an identical repeat is
     * told apart from a changed one. */
    private val lastRejectedSignature = HashMap<String, String>()

    /** How many times this exact call has failed, for any reason. */
    fun count(signature: String): Int = failed[signature] ?: 0

    /**
     * Records one failure of this exact call.
     *
     * Returns true when the call has now failed [maxFailedSignature] times,
     * which means the task is stuck on it and must stop.
     */
    fun failed(signature: String): Boolean {
        val n = count(signature) + 1
        failed[signature] = n
        return n >= maxFailedSignature
    }

    /**
     * Records one call that could not run at all — an unknown tool, invalid
     * arguments, a tool whose budget is spent.
     *
     * The rule is the same for every reason: a refusal that the model does
     * NOT react to is stuck. The old code counted only calls that ran and
     * failed, so a model that repeated a rejected call forever was never
     * caught.
     *
     * An IDENTICAL repeat is not counted here. The repeat breaker already
     * owns that case, and it owns it better: it gives the model one
     * correction and then stops. This counter is for the case the breaker
     * cannot see — the model that keeps asking for the same impossible
     * thing with CHANGED arguments, so every call looks new to the
     * per-signature count but the refusal is the same.
     *
     * Returns true when the tool has now been refused [maxRejectedTool]
     * times in a row this way, which means the task is stuck on it.
     */
    fun rejected(toolName: String, signature: String): Boolean {
        if (lastRejectedSignature[toolName] == signature) return false
        lastRejectedSignature[toolName] = signature
        val n = (failedTools[toolName] ?: 0) + 1
        failedTools[toolName] = n
        return n >= maxRejectedTool
    }
}
