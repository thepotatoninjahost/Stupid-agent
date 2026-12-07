package host.vorv.learn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LearningLedgerTest {

    private fun row(
        ts: Long,
        kind: LearningLedger.Kind,
        input: String,
        output: String,
    ) = LearningLedger.Row(ts = ts, kind = kind, inputText = input, outputText = output)

    @Test
    fun `a plain answer to a plain question is training material`() {
        val ledger = listOf(row(1, LearningLedger.Kind.CHAT_ASSISTANT, "how do I build", "run ./gradlew assembleDebug"))
        val dataset = LearningLedger.dataset(ledger, includeVal = true)
        assertEquals(1, dataset.size)
        assertEquals("run ./gradlew assembleDebug", dataset.first().output)
    }

    @Test
    fun `a tool result is never a training target`() {
        val ledger = listOf(
            row(1, LearningLedger.Kind.TOOL_CALL, "file_read", "fun main() {}"),
            row(2, LearningLedger.Kind.RESEARCH_NOTE, "what is qlora", "from the page: ..."),
        )
        assertTrue(LearningLedger.dataset(ledger, includeVal = true).isEmpty())
        assertFalse(LearningLedger.Kind.TOOL_CALL.isTrainingTarget)
    }

    @Test
    fun `a short no after an answer is a correction and weighs the most`() {
        assertTrue(LearningLedger.isCorrection("no, use the other model", "I chose Qwen"))
        assertTrue(LearningLedger.isCorrection("wrong", "here is the plan"))
        assertTrue(LearningLedger.isCorrection("use ktlint instead", "run detekt"))
        assertFalse(LearningLedger.isCorrection("no", null))

        // A-22: the comparison is with the previous USER request. A real re-ask
        // in new words is a correction even when the answer shares few words.
        assertTrue(
            LearningLedger.isCorrection(
                "change the button color to green",
                "I changed the button colour to red.",
                "change the button color to red",
            )
        )
        // A user turn that merely echoes the assistant's wording is not a
        // re-ask of the previous request.
        assertFalse(
            LearningLedger.isCorrection(
                "quantum entanglement links two particles",
                "Quantum entanglement links two particles.",
                "explain quantum entanglement",
            )
        )
        assertTrue(
            LearningLedger.weightFor(LearningLedger.Kind.CORRECTION) >
                LearningLedger.weightFor(LearningLedger.Kind.CHAT_ASSISTANT)
        )
    }

    // A-140: these fixtures stayed on the safe side of four rules.
    @Test
    fun `blank dedupe keys still split by position, not by a key collision`() {
        // Every row here has an empty dedupeKey. The old set-based rule marked
        // every blank-key row VAL once one of them was in the newest slice.
        val rows = (1..20).map {
            row(it.toLong(), LearningLedger.Kind.CHAT_ASSISTANT, "q$it", "a$it")
        }
        val split = LearningLedger.assignSplits(rows)
        assertEquals(2, split.count { it.split == LearningLedger.Split.VAL })
        assertTrue(split.filter { it.split == LearningLedger.Split.VAL }.all { it.ts >= 19 })
    }

    @Test
    fun `pruning six corrections still enforces the cap`() {
        val rows = (1..6).map {
            row(it.toLong(), LearningLedger.Kind.CORRECTION, "q$it", "a$it")
        }
        val pruned = LearningLedger.prune(rows, keep = 4)
        assertEquals("the cap must hold even when every row is a correction", 4, pruned.size)
    }

    @Test
    fun `forgetting rust keeps trust and crust`() {
        val rows = listOf(
            row(1, LearningLedger.Kind.CHAT_ASSISTANT, "rust lifetimes", "use a borrow"),
            row(2, LearningLedger.Kind.CHAT_ASSISTANT, "trust the plan", "keep the receipt"),
            row(3, LearningLedger.Kind.CHAT_ASSISTANT, "crust recipe", "bake it"),
        )
        val kept = LearningLedger.forget(rows, "rust")
        assertEquals("only the whole-word match may be deleted", 2, kept.size)
        assertTrue(kept.any { it.inputText == "trust the plan" })
        assertTrue(kept.any { it.inputText == "crust recipe" })
    }

    @Test
    fun `a repeated fact strengthens instead of adding a row`() {
        val first = row(10, LearningLedger.Kind.CHAT_ASSISTANT, "which distro", "debian 12 bookworm")
        var ledger = LearningLedger.ingest(emptyList(), first)
        val weightAfterFirst = ledger.single().weight
        ledger = LearningLedger.ingest(ledger, first.copy(ts = 20))
        assertEquals(1, ledger.size)
        assertTrue(ledger.single().weight > weightAfterFirst)
        assertTrue(ledger.single().weight <= LearningLedger.MAX_WEIGHT)
    }

    @Test
    fun `the weights never exceed the cap however often a fact repeats`() {
        var ledger = listOf(row(1, LearningLedger.Kind.CORRECTION, "q", "a"))
        repeat(40) { ledger = LearningLedger.ingest(ledger, row(1, LearningLedger.Kind.CORRECTION, "q", "a")) }
        assertTrue(ledger.single().weight <= LearningLedger.MAX_WEIGHT)
    }

    @Test
    fun `validation is the newest tenth and training never sees it`() {
        var ledger = emptyList<LearningLedger.Row>()
        for (i in 1..20) {
            ledger = LearningLedger.ingest(ledger, row(i.toLong(), LearningLedger.Kind.CHAT_ASSISTANT, "q$i", "a$i"))
        }
        val split = LearningLedger.assignSplits(ledger)
        val valRows = split.filter { it.split == LearningLedger.Split.VAL }
        assertEquals(2, valRows.size)
        assertTrue(valRows.all { it.ts >= 19 })
        assertEquals(18, LearningLedger.dataset(ledger, includeVal = false).size)
    }

    /**
     * C-3 (code review, 2026-11-20): the hold-out set only grows. The old rule
     * took the newest tenth by position every time, so rows 19 and 20 were
     * validation at generation 1 and silently became TRAIN at generation 2 —
     * after their score had been used to promote a generation. Every later
     * validation loss then measured partly on data the model had fitted.
     */
    @Test
    fun `a validation row is never demoted to training`() {
        var ledger = emptyList<LearningLedger.Row>()
        for (i in 1..20) {
            ledger = LearningLedger.ingest(ledger, row(i.toLong(), LearningLedger.Kind.CHAT_ASSISTANT, "q$i", "a$i"))
        }
        val first = LearningLedger.assignSplits(ledger)
        val heldOut = first.filter { it.split == LearningLedger.Split.VAL }.map { it.dedupeKey }.toSet()
        assertEquals(2, heldOut.size)

        // Persist what was held out (that is what LearningStore does), then
        // ten newer rows arrive.
        var persisted = first
        for (i in 21..30) {
            persisted = LearningLedger.ingest(persisted, row(i.toLong(), LearningLedger.Kind.CHAT_ASSISTANT, "q$i", "a$i"))
        }
        val second = LearningLedger.assignSplits(persisted)

        assertTrue(
            "the generation-1 validation rows came back as training material",
            second.filter { it.dedupeKey in heldOut }.all { it.split == LearningLedger.Split.VAL },
        )
        // New rows are ADDED to the hold-out set, not swapped in for it.
        assertEquals(heldOut.size + 3, second.count { it.split == LearningLedger.Split.VAL })
        // And the training set really excludes them.
        val trained = LearningLedger.dataset(persisted)
            .map { it.output }
            .toSet()
        assertFalse(trained.contains("a19"))
        assertFalse(trained.contains("a20"))
    }

    @Test
    fun `an unheld corpus still trains on everything`() {
        val ledger = (1..9).map { row(it.toLong(), LearningLedger.Kind.CHAT_ASSISTANT, "q$it", "a$it") }
        val split = LearningLedger.assignSplits(ledger)
        assertTrue(split.all { it.split == LearningLedger.Split.TRAIN })
        assertEquals(9, LearningLedger.dataset(split).size)
    }

    /**
     * A-21: `dropCount` counted corrections but the candidate list excluded
     * them, so a ledger made mostly of corrections came back over its cap.
     */
    @Test
    fun `pruning enforces the cap even when every row is a correction`() {
        val rows = (1..6).map {
            row(it.toLong(), LearningLedger.Kind.CORRECTION, "no $it", "answer $it")
        }
        val kept = LearningLedger.prune(rows, keep = 3)
        assertEquals("the cap is a cap: ${kept.size} rows survived", 3, kept.size)
        assertTrue("corrections are dropped last, not never", kept.all { it.kind == LearningLedger.Kind.CORRECTION })
    }

    @Test
    fun `pruning drops low weight oldest rows first and protects corrections`() {
        val rows = (1..10).map { row(it.toLong(), LearningLedger.Kind.CHAT_ASSISTANT, "q$it", "a$it") } +
            LearningLedger.Row(ts = 1, kind = LearningLedger.Kind.CORRECTION, inputText = "q0", outputText = "a0", weight = 2.0)
        val kept = LearningLedger.prune(rows, keep = 4)
        assertEquals(4, kept.size)
        assertTrue(kept.any { it.kind == LearningLedger.Kind.CORRECTION })
        assertFalse(kept.any { it.inputText == "q1" })
    }

    @Test
    fun `forgetting a topic removes it from the corpus`() {
        val rows = listOf(
            row(1, LearningLedger.Kind.CHAT_ASSISTANT, "what is rust", "rust is a language"),
            row(2, LearningLedger.Kind.CHAT_ASSISTANT, "how do I build", "run gradlew"),
        )
        val kept = LearningLedger.forget(rows, "rust")
        assertEquals(1, kept.size)
        assertTrue(LearningLedger.dataset(kept, includeVal = true).none { it.output.contains("rust") })
    }

    @Test
    fun `the export is one valid json line per example and escapes quotes`() {
        val rows = listOf(row(1, LearningLedger.Kind.CHAT_ASSISTANT, "say \"hi\"", "line1\nline2"))
        val jsonl = LearningLedger.exportJsonl(rows)
        assertEquals(1, jsonl.lines().size)
        assertTrue(jsonl.contains("\\\""))
        assertTrue(jsonl.contains("\\n"))
    }

    @Test
    fun `the export carries the validation rows too, so the trainer sees every example`() {
        val rows = (1..20).map { row(it.toLong(), LearningLedger.Kind.CHAT_ASSISTANT, "q$it", "a$it") }
        val jsonl = LearningLedger.exportJsonl(rows)
        assertEquals(20, jsonl.lines().size)
        assertTrue(jsonl.contains("\"q20\""))
    }

    @Test
    fun `the export count is the lines written, not the ledger total`() {
        // A-272: tool calls and blank turns are ledger rows but never lines.
        val rows = listOf(
            row(1, LearningLedger.Kind.TOOL_CALL, "file_read", "fun main() {}"),
            row(2, LearningLedger.Kind.CHAT_ASSISTANT, "q1", "a1"),
            row(3, LearningLedger.Kind.CHAT_ASSISTANT, "q2", ""),
            row(4, LearningLedger.Kind.CORRECTION, "q3", "a3"),
        )
        val jsonl = LearningLedger.exportJsonl(rows)
        assertEquals(2, LearningLedger.exportCount(rows))
        assertEquals(LearningLedger.exportCount(rows), jsonl.lines().size)
        assertTrue(jsonl.lines().none { it.isBlank() })
    }

    @Test
    fun `stats count only answerable rows and report dedupe`() {
        val rows = listOf(
            row(1, LearningLedger.Kind.CHAT_ASSISTANT, "q", "a"),
            row(2, LearningLedger.Kind.TOOL_CALL, "ls", "out"),
        )
        val stats = LearningLedger.stats(rows)
        assertEquals(2, stats.rows)
        assertEquals(1, stats.examples)
        assertTrue(stats.dedupeRatio >= 0.0)
    }
}
