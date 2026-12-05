package host.vorv.learn

import org.junit.Assert.assertEquals
import org.junit.Test

/** #58: "art" must not delete "start", "party" or "article". */
class LearningLedgerForgetTest {

    private fun row(id: String, text: String) = LearningLedger.Row(
        ts = 1_700_000_000_000,
        kind = LearningLedger.Kind.CHAT_ASSISTANT,
        sessionId = id,
        inputText = "question $id",
        outputText = text,
    )

    @Test
    fun `a topic matches whole words only`() {
        val rows = listOf(
            row("a", "start the build"),
            row("b", "the party is at home"),
            row("c", "an article about painting"),
            row("d", "the art project is done"),
        )
        val kept = LearningLedger.forget(rows, "art")
        assertEquals("only the row that says art may go", 3, kept.size)
        assertEquals(listOf("a", "b", "c"), kept.map { it.sessionId })
    }

    @Test
    fun `a multi-word topic needs every word`() {
        val rows = listOf(
            row("a", "the art project"),
            row("b", "the art of noise"),
        )
        assertEquals(listOf("b"), LearningLedger.forget(rows, "art project").map { it.sessionId })
    }
}
