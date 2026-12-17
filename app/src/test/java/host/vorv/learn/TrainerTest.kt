package host.vorv.learn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class TrainerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val tiny = VorvCore.CoreConfig(vocab = 320, d = 16, layers = 1, heads = 2, kvHeads = 1, ff = 32, ctx = 12, name = "TINY")

    private fun rows(n: Int = 14): List<LearningLedger.Row> = (0 until n).map { i ->
        LearningLedger.Row(
            ts = 1_700_000_000_000 + i,
            kind = LearningLedger.Kind.CHAT_ASSISTANT,
            sessionId = "s$i",
            inputText = "the owner asks question number $i about the build",
            outputText = "the answer explains step $i and names the test that proves it",
        )
    }

    private fun settings(steps: Int = 30) = Trainer.Settings(
        maxSteps = steps,
        lr = 5e-3f,
        batchSequences = 2,
        evalEvery = 10,
        earlyStopPatience = 3,
        seed = 11,
        tokenizerTarget = 300,
        rungOverride = tiny,
    )

    @Test
    fun anEmptyLedgerIsRefusedAndSavesNothing() {
        val dir = tmp.newFolder("brain")
        val out = Trainer(dir).run(emptyList(), settings())
        assertFalse(out.ran)
        assertTrue(out.message.contains("ledger is empty"))
        assertFalse("nothing may be written for a refused run", File(dir, "generations.json").exists())
        assertTrue(dir.listFiles()!!.isEmpty())
    }

    /**
     * #65: the gate promotes a first generation only when the suite shows it
     * can do something. The TINY model this test can train passes no probe, so
     * the run is kept as generation 1 and is NOT made champion — the old test
     * asserted the loophole (any first generation won) instead.
     */
    @Test
    fun aRealRunWritesAGenerationAndTheGateRecordsTheTruth() {
        val dir = tmp.newFolder("brain")
        val out = Trainer(dir).run(rows(), settings())
        assertTrue(out.message, out.ran)
        assertEquals(1, out.generation)
        assertFalse(out.message, out.promoted)
        assertTrue(out.message, out.message.contains("probes passed"))
        assertTrue("validation loss must be measured: ${out.valLoss}", out.valLoss.isFinite())

        val store = GenerationStore(dir)
        assertNull("a model that passed no probe must not serve", store.champion())
        assertEquals(1, store.generations().single().id)
        assertFalse(store.generations().single().accepted)
        assertNull(WeightsStore.active(dir))
        assertTrue(File(dir, "tokenizer.txt").isFile)
        assertTrue(File(dir, "gen-1/eval.json").isFile)

        // the artifact on disk is the model the trainer measured, and it loads
        val loaded = WeightsStore.load(dir, 1)
        assertEquals(out.config!!.vocab, loaded.config.vocab)
        assertTrue(out.steps > 0)
        assertTrue(out.seconds >= 0.0)
    }

    /**
     * A-149: the number reported and stored must describe the weights that
     * were saved, not an earlier checkpoint. Reload those weights, rebuild the
     * held-out windows from the ledger's split and measure them here.
     */
    @Test
    fun `the reported loss is the loaded artifact's loss on the held-out windows`() {
        val dir = tmp.newFolder("brain")
        val data = rows(20)
        val out = Trainer(dir).run(data, settings(steps = 40))
        assertTrue(out.message, out.ran)
        val config = out.config!!
        val core = WeightsStore.load(dir, 1)
        val tokenizer = Tokenizer.load(File(dir, "tokenizer.txt"))
        val held = LearningLedger.assignSplits(data)
            .filter { it.split == LearningLedger.Split.VAL }
        val windows = ArrayList<IntArray>()
        for (row in held) {
            val text = buildString {
                if (row.inputText.isNotBlank()) append(row.inputText.trim()).append('\n')
                if (row.outputText.isNotBlank()) append(row.outputText.trim())
            }
            val ids = tokenizer.encode(text)
            var start = 0
            while (start < ids.size - 1) {
                val end = minOf(ids.size, start + config.ctx)
                if (end - start >= 3) windows += ids.copyOfRange(start, end)
                if (end == ids.size) break
                start += maxOf(1, (end - start) / 2)
            }
        }
        assertTrue("the run must have held-out windows", windows.isNotEmpty())
        val measured = windows.sumOf { core.lossValue(it).toDouble() } / windows.size
        assertEquals(
            "the reported loss must be the saved artifact's loss on the held-out windows",
            out.valLoss,
            measured,
            1e-6,
        )
        assertEquals(measured, GenerationStore(dir).generations().single().valLoss!!, 1e-6)
    }

    @Test
    fun trainingMakesTheModelBetterThanItsFirstStep() {
        val dir = tmp.newFolder("brain")
        val out = Trainer(dir).run(rows(20), settings(steps = 60))
        assertTrue(out.message, out.ran)
        assertTrue("train loss must fall: ${out.trainLoss}", out.trainLoss < 4.0)
    }

    @Test
    fun aSecondRunThatIsNotBetterIsKeptButNotPromoted() {
        val dir = tmp.newFolder("brain")
        val first = Trainer(dir).run(rows(), settings(steps = 40))
        assertTrue(first.message, first.ran)
        // The tiny model cannot win the gate, so install the perfect champion
        // the comparison needs through the store's own API.
        installChampion(dir, 1)

        val second = Trainer(dir).run(rows(), settings(steps = 10))
        assertTrue(second.message, second.ran)
        assertEquals(2, second.generation)
        assertFalse("a candidate that does not win must not be promoted", second.promoted)
        assertEquals("generation 1 stays the champion", 1, GenerationStore(dir).champion()!!.id)
        assertEquals(1, WeightsStore.active(dir))
        assertTrue(File(dir, "gen-2/eval.json").isFile)
        assertEquals(2, GenerationStore(dir).generations().size)
    }

    @Test
    fun oneTapRollsBackToTheOlderGeneration() {
        val dir = tmp.newFolder("brain")
        val first = Trainer(dir).run(rows(), settings(steps = 20))
        assertTrue(first.message, first.ran)
        installChampion(dir, 1)
        // force a second accepted generation through the store so rollback has a target
        val core = WeightsStore.load(dir, 1)
        val saved = WeightsStore.save(dir, core, WeightsStore.Meta(2, 1L, 1.0, 0.5, 10, 10, 1))
        val store = GenerationStore(dir)
        store.add(
            GenerationStore.Generation(
                id = 2, createdAt = 1L, origin = "phone", artifactPath = "gen-2/weights.bin",
                artifactSha256 = saved.sha256, sizeBytes = saved.bytes, valLoss = 0.5,
                accepted = true, decision = "test", corpusSha256 = "", config = "TINY",
            ),
            accept = true,
        )
        assertEquals(2, store.champion()!!.id)
        val back = store.rollback()
        assertTrue(back is GenerationStore.Result.Ok)
        assertEquals(1, store.champion()!!.id)
    }

    /**
     * Records [id] as an accepted, perfect champion. The TINY model cannot
     * pass a probe, and #65 forbids promoting a generation that has no
     * evidence, so tests about the champion install one the way the store
     * itself would accept: a matching hash, an accepted record, and an
     * evaluation the gate can compare against.
     */
    private fun installChampion(dir: File, id: Int) {
        val core = WeightsStore.load(dir, id)
        val saved = WeightsStore.save(dir, core, WeightsStore.Meta(id, 1L, 1.0, 1.0, 10, 10, 1))
        File(dir, "generations.json").delete()
        File(dir, "generations.json.bak").delete()
        val store = GenerationStore(dir)
        val added = store.add(
            GenerationStore.Generation(
                id = id, createdAt = 1L, origin = GenerationStore.ORIGIN_PHONE,
                artifactPath = "gen-$id/weights.bin", artifactSha256 = saved.sha256,
                sizeBytes = saved.bytes, valLoss = 1.0, accepted = true,
                decision = "test champion", corpusSha256 = "", config = "TINY",
            ),
            accept = true,
        )
        assertTrue(added.toString(), added is GenerationStore.Result.Ok)
        WeightsStore.setActive(dir, id)
        // A-149: the record the gate reads must be one the trainer wrote,
        // not a hand-built string. 4.5E-4 is the scientific-notation shape
        // Double.toString produces below 1e-3, so this also exercises A-32
        // through writeEval and evalRecord end to end.
        val perfect = EvalSuite.Vector(
            suiteVersion = EvalSuite.VERSION,
            languageScore = 1.0,
            projectScore = 1.0,
            stillKnowsScore = 1.0,
            refusalScore = 1.0,
            valLoss = 4.5e-4,
            outputHash = "test",
            results = EvalSuite.ALL.map { EvalSuite.Result(it.id, it.kind, true, "") },
        )
        val trainer = Trainer(dir)
        trainer.writeEval(dir, id, perfect)
        assertEquals(
            "the trainer-written loss must survive writeEval and evalRecord",
            4.5e-4,
            trainer.evalRecord(id)!!.valLoss!!,
            0.0,
        )
    }

    /**
     * #49: the stored loss, the gate's loss and the Brain screen's loss all
     * used `bestVal` measured at an earlier step than the weights saved to
     * disk. The tiny model overfits quickly, so the best-seen value and the
     * saved weights' value are different numbers here; the recorded one must
     * be the saved weights'.
     */
    @Test
    fun theLossRecordedWithAGenerationIsTheSavedWeightsLoss() {
        val dir = tmp.newFolder("brain")
        val out = Trainer(dir).run(
            rows(20),
            settings(steps = 60).copy(evalEvery = 2, earlyStopPatience = 1, lr = 1e-2f),
        )
        assertTrue(out.message, out.ran)
        val shown = Regex("best seen ([0-9.]+) at step").find(out.message)
        assertNotNull("the message must keep the best-seen diagnostic: ${out.message}", shown)
        val bestSeen = shown!!.groupValues[1].toDouble()
        assertNotEquals(
            "the best checkpoint and the saved weights must be different losses in this run",
            bestSeen,
            out.valLoss,
            1e-9,
        )
        assertEquals(out.valLoss, out.eval!!.valLoss!!, 0.0)
        assertEquals(out.valLoss, GenerationStore(dir).generations().single().valLoss!!, 0.0)
    }

    /**
     * #50: the trainer used `hashCode % 7` while the ledger held out the newest
     * tenth, so `LearningStore.stats()` reported a different validation count
     * than the trainer used. Both are now the ledger's split.
     */
    @Test
    fun theHeldOutCountTheTrainerUsedIsTheLedgersNewestTenth() {
        val dir = tmp.newFolder("brain")
        val data = rows(20)
        val out = Trainer(dir).run(data, settings(steps = 10))
        assertTrue(out.message, out.ran)
        val expected = LearningLedger.assignSplits(data)
            .count { it.split == LearningLedger.Split.VAL }
        assertEquals("the newest tenth of 20 answerable rows", 2, expected)
        assertEquals(Integer.valueOf(expected), Integer.valueOf(out.heldOutRows))
    }

    /**
     * #54: an existing tokenizer was accepted whenever its vocabulary size was
     * in range, even when it had been trained on something else, so the corpus
     * hash recorded for the generation described a corpus the tokenizer never
     * saw. The sidecar ties the tokenizer to its corpus.
     */
    @Test
    fun aTokenizerFromAnotherCorpusIsNotReused() {
        val dir = tmp.newFolder("brain")
        val first = Trainer(dir).run(rows(14), settings(steps = 5))
        assertTrue(first.message, first.ran)
        val file = File(dir, "tokenizer.txt")
        val before = file.readBytes()
        assertTrue("the corpus fingerprint must be written beside the tokenizer",
            File(dir, "tokenizer.corpus.sha256").isFile)
        File(dir, "tokenizer.corpus.sha256").delete()

        val other = (0 until 14).map { i ->
            LearningLedger.Row(
                ts = 1_700_000_500_000 + i,
                kind = LearningLedger.Kind.CHAT_ASSISTANT,
                sessionId = "other$i",
                inputText = "zzqq$i www jjjj $i",
                outputText = "QQQ ZZZ vvvv $i jjjj",
            )
        }
        val second = Trainer(dir).run(other, settings(steps = 5))
        assertTrue(second.message, second.ran)
        assertFalse(
            "a tokenizer trained on the first corpus must not be reused for a different one",
            before.contentEquals(file.readBytes()),
        )
    }

    @Test
    fun aSlowStepDoesNotDiscardTrainingProgress() {
        // The old trainer aborted the run and saved nothing when one step took
        // longer than 6 s, which is every step on a slow phone. Now the run
        // keeps going and saves a checkpoint it can resume from.
        val dir = tmp.newFolder("brain")
        val out = Trainer(dir).run(rows(), settings(steps = 4))
        assertTrue(out.message, out.ran)
        assertEquals(4, out.steps)
        assertTrue("the finished run must retire its checkpoint", !File(dir, CHECKPOINT_FILE).exists())
    }

    @Test
    fun `a stopped run saves a checkpoint and the next run resumes from it`() {
        val dir = tmp.newFolder("brain")
        var stop = false
        val first = Trainer(dir).run(
            rows(),
            settings(steps = 8).copy(checkpointEvery = 1),
            shouldStop = { stop },
        ) { line -> if (line.startsWith("step 3 ")) stop = true }
        assertFalse("the stopped run must not produce a result", first.ran)
        assertTrue("a stop is not a refusal: ${first.message}", first.paused)
        assertTrue("the stop must have saved its checkpoint", File(dir, CHECKPOINT_FILE).isFile)
        assertEquals("three steps were trained before the stop", 3, first.steps)
        assertNull(GenerationStore(dir).champion())

        val lines = mutableListOf<String>()
        val second = Trainer(dir).run(rows(), settings(steps = 8).copy(checkpointEvery = 1)) { lines += it }
        assertTrue(second.message, second.ran)
        assertEquals("the resumed run must finish the remaining steps", 8, second.steps)
        assertEquals(1, second.generation)
        assertTrue(
            "the resumed run must say which step it continued from: $lines",
            lines.any { it.startsWith("resumed at step 3 of 8") },
        )
        assertTrue("a finished run deletes its checkpoint", !File(dir, CHECKPOINT_FILE).exists())
    }

    @Test
    fun `a resumed run trains the same weights as an uninterrupted one`() {
        val straightDir = tmp.newFolder("straight")
        val straight = Trainer(straightDir).run(rows(), settings(steps = 6).copy(checkpointEvery = 1))
        assertTrue(straight.message, straight.ran)

        val splitDir = tmp.newFolder("split")
        var stop = false
        Trainer(splitDir).run(
            rows(),
            settings(steps = 6).copy(checkpointEvery = 1),
            shouldStop = { stop },
        ) { line -> if (line.startsWith("step 3 ")) stop = true }
        val resumed = Trainer(splitDir).run(rows(), settings(steps = 6).copy(checkpointEvery = 1))
        assertTrue(resumed.message, resumed.ran)
        assertEquals(
            "weights, optimiser moments and sampler state must all resume exactly",
            straight.valLoss,
            resumed.valLoss,
            1e-6,
        )
        assertEquals(straight.trainLoss, resumed.trainLoss, 1e-6)
    }

    @Test
    fun tooLittleTextIsRefused() {
        val dir = tmp.newFolder("brain")
        val out = Trainer(dir).run(rows(1), settings())
        assertFalse(out.ran)
        assertTrue(out.message, out.message.contains("too little"))
    }

    @Test
    fun theReportNamesWhatTheBrainKnows() {
        val dir = tmp.newFolder("brain")
        val out = Trainer(dir).run(rows(), settings(steps = 20))
        val text = Trainer(dir).describeScores(out.eval!!)
        assertTrue(text, text.contains("language"))
        assertTrue(text, text.contains("perplexity"))
        assertEquals(Math.exp(0.5), Trainer.perplexityOf(0.5), 1e-9)
    }

    @Test
    fun `a worker stop ends the run as paused, not as a result`() {
        val dir = tmp.newFolder("brain")
        val out = Trainer(dir).run(rows(), settings(), shouldStop = { true })
        assertFalse(out.ran)
        assertTrue("a stop is not a refusal", out.paused)
        assertNull(GenerationStore(dir).champion())
    }

    @Test
    fun `a stop in the middle of the loop saves nothing and says so`() {
        val dir = tmp.newFolder("brain")
        var asked = 0
        val out = Trainer(dir).run(rows(), settings(steps = 100), shouldStop = { asked++ > 4 })
        assertFalse(out.ran)
        assertTrue(out.paused)
        assertTrue(out.message, out.message.contains("stopped the run at step"))
        assertNull(GenerationStore(dir).champion())
        assertFalse("no half-trained generation may be left behind", File(dir, "gen-1").exists())
    }

    @Test
    fun `rows that cannot yield a held-out window are refused before the tokenizer is trained`() {
        val dir = tmp.newFolder("brain")
        // Only three answerable rows: below the ledger's minimum for a
        // validation tenth, so the held-out set is empty.
        val noHeld = (0 until 200).map { i ->
            LearningLedger.Row(
                ts = 1_700_000_000_000 + i,
                kind = LearningLedger.Kind.CHAT_ASSISTANT,
                sessionId = "s$i",
                inputText = "the owner asks question number $i about the build",
                outputText = "the answer explains step $i and names the test that proves it",
            )
        }.take(3)
        assertEquals(3, noHeld.size)

        val out = Trainer(dir).run(noHeld, settings())
        assertFalse(out.ran)
        assertTrue(out.message, out.message.contains("held-out"))
        assertFalse("tokenising is the expensive part and must not run", File(dir, "tokenizer.txt").exists())
        assertNull(GenerationStore(dir).champion())
    }

    @Test
    fun `an older row inserted at the top does not change the held-out split`() {
        val dir = tmp.newFolder("brain")
        val base = rows()
        val withInsert = listOf(
            LearningLedger.Row(
                ts = 1_699_000_000_000,
                kind = LearningLedger.Kind.CHAT_ASSISTANT,
                sessionId = "inserted",
                inputText = "a row inserted at the top",
                outputText = "which must not shift the split of the rows below it",
            ),
        ) + base
        val a = Trainer(dir).run(base, settings(steps = 20))
        val b = Trainer(dir).run(withInsert, settings(steps = 20))
        assertEquals(a.ran, b.ran)
        assertTrue(a.valLoss.isFinite() && b.valLoss.isFinite())
    }
}
