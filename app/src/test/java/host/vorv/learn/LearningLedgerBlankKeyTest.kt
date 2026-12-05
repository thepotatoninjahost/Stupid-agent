package host.vorv.learn

import org.junit.Assert.assertEquals
import org.junit.Test

/** #59: rows built without a key all share "". Only the newest one is held out. */
class LearningLedgerBlankKeyTest {

    @Test
    fun `blank keys do not hold out every blank-key row`() {
        val rows = (0 until 14).map { i ->
            LearningLedger.Row(
                ts = 1_700_000_000_000 + i,
                kind = LearningLedger.Kind.CHAT_ASSISTANT,
                sessionId = "s$i",
                inputText = "question $i",
                outputText = "answer $i",
            )
        }
        val split = LearningLedger.assignSplits(rows)
        assertEquals(
            "exactly the newest tenth (one of 14) may be validation",
            1,
            split.count { it.split == LearningLedger.Split.VAL },
        )
    }
}
