package host.vorv.learn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 0.9.48: the Brain screen showed a run as RUNNING with rows and no
 * generation and never moved. The trainer reported progress only on an
 * evaluation step (every 40 steps by default, and not at all during the
 * tokenizer's hundreds of merge rounds), so the run row stayed at
 * "Training started." for minutes.
 */
class TrainingProgressTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val tiny = VorvCore.CoreConfig(
        vocab = 320, d = 16, layers = 1, heads = 2, kvHeads = 1, ff = 32, ctx = 12, name = "TINY",
    )

    private fun rows(n: Int = 14): List<LearningLedger.Row> = (0 until n).map { i ->
        LearningLedger.Row(
            ts = 1_700_000_000_000 + i,
            kind = LearningLedger.Kind.CHAT_ASSISTANT,
            sessionId = "s$i",
            inputText = "the owner asks question number $i about the build",
            outputText = "the answer explains step $i and names the test that proves it",
        )
    }

    @Test
    fun `training reports every step so the run row moves before an evaluation`() {
        val dir = tmp.newFolder("brain")
        val lines = mutableListOf<String>()
        val settings = Trainer.Settings(
            maxSteps = 4,
            lr = 5e-3f,
            batchSequences = 2,
            evalEvery = 100,
            earlyStopPatience = 3,
            seed = 11,
            tokenizerTarget = 300,
            rungOverride = tiny,
        )
        val out = Trainer(dir).run(rows(), settings) { lines += it }

        assertTrue("the run must complete: ${out.message}", out.ran)
        assertTrue("the first training step must be reported: $lines", lines.any { it.startsWith("step 1") })
        assertTrue("the second training step must be reported: $lines", lines.any { it.startsWith("step 2") })
        assertEquals("four steps must produce four step lines", 4, lines.count { it.startsWith("step ") })
    }
}
