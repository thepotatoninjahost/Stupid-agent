package host.vorv.learn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * A-30: `TrainingWorker` hands every ledger row to `Trainer`, which built the
 * corpus from all of them — tool output, raw user turns and research notes
 * included — and sampled every window with `nextInt`, so the weight system
 * never reached the optimiser.
 */
class TrainerRulesTest {

    private fun row(ts: Long, kind: LearningLedger.Kind, input: String, output: String) =
        LearningLedger.Row(ts = ts, kind = kind, inputText = input, outputText = output)

    @Test
    fun `only an answerable exchange is training material`() {
        val rows = listOf(
            row(1, LearningLedger.Kind.CHAT_ASSISTANT, "how do I build", "run ./gradlew assembleDebug"),
            row(2, LearningLedger.Kind.CORRECTION, "no, use ktlint", "ktlint --format"),
            row(3, LearningLedger.Kind.TOOL_CALL, "file_read", "fun main() {}"),
            row(4, LearningLedger.Kind.RESEARCH_NOTE, "what is qlora", "from the page: ..."),
            row(5, LearningLedger.Kind.CHAT_USER, "hello there", ""),
            row(6, LearningLedger.Kind.CHAT_ASSISTANT, "only a question", ""),
        )

        val trainable = trainableRows(rows)

        assertEquals(2, trainable.size)
        assertTrue(trainable.all { it.kind.isTrainingTarget })
        assertTrue("both sides must be present", trainable.all { it.inputText.isNotBlank() && it.outputText.isNotBlank() })
    }

    @Test
    fun `a heavier row is sampled more often`() {
        val weights = listOf(0.6, 2.0)
        val rng = Random(7)
        var heavy = 0
        repeat(4_000) { if (weightedIndex(weights, rng) == 1) heavy++ }
        // Expected share is 2.0 / 2.6 ≈ 77%; 4,000 draws put 70% far outside noise.
        assertTrue("the correction was drawn $heavy of 4,000 times", heavy > 2_800)
    }
}
