package host.vorv.reason

/**
 * Evidence-weighted truth for one belief (docs/PLAN-REASONING-CORE.md §4.1).
 *
 *   frequency  f = w+ / (w+ + w-)
 *   confidence c = (w+ + w-) / (w+ + w- + 1)
 *
 * A weight is scaled by [SCALE] so one strong source (0.9) gives w = 3.6 and
 * c = 3.6 / 4.6 ≈ 0.78. Counts are append-only through evidence rows; a
 * revision raises one side and never overwrites the old record.
 */
data class Truth(
    val positive: Double = 0.0,
    val negative: Double = 0.0,
) {
    val total: Double get() = positive + negative

    /** Ratio of positive evidence; 0 when there is no evidence. */
    val frequency: Double get() = if (total <= 0.0) 0.0 else positive / total

    /** Confidence rises with the amount of evidence and stays below 1. */
    val confidence: Double get() = if (total <= 0.0) 0.0 else total / (total + 1.0)

    val isContradictory: Boolean get() = positive > 0.0 && negative > 0.0

    fun revise(weight: Double, negated: Boolean = false): Truth {
        val w = weight.coerceIn(0.0, 1.0) * SCALE
        return if (negated) copy(negative = negative + w) else copy(positive = positive + w)
    }

    companion object {
        /** Conservative scaling constant, named and tested on its own. */
        const val SCALE = 4.0

        /** The controller answers a belief only at or above this confidence. */
        const val ANSWER_THRESHOLD = 0.6

        fun fromWeight(weight: Double, negated: Boolean = false): Truth =
            Truth().revise(weight, negated)
    }
}
