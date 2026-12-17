package host.vorv.learn

import java.io.File
import java.security.MessageDigest
import kotlin.math.ln
import kotlin.random.Random

/**
 * Step 9: the on-phone trainer.
 *
 * It reads the learning ledger, tokenises it with the owner's own merges,
 * trains a [VorvCore] with AdamW, measures the held-out slice, runs the frozen
 * [EvalSuite] against the candidate, asks [PromotionGate] whether it may serve,
 * and only then records it in [GenerationStore]. A candidate that loses is
 * still written and still described in the Brain screen: a refusal is a
 * result, never a silence.
 *
 * Nothing here is Android-specific, so the whole loop is exercised by unit
 * tests on tiny models before a phone ever runs it.
 */
class Trainer(private val brainDir: File) {

    data class Settings(
        val budgetBytes: Long = 900L * 1024 * 1024,
        val maxSteps: Int = 240,
        val lr: Float = 3e-3f,
        val batchSequences: Int = 2,
        val evalEvery: Int = 40,
        val earlyStopPatience: Int = 3,
        val seed: Long = 1234,
        val tokenizerTarget: Int = 1024,
        /** Tests pin a tiny architecture; the phone passes null and gets the measured rung. */
        val rungOverride: VorvCore.CoreConfig? = null,
        /** Refuse to keep training a step that would take longer than this. */
        val maxSecondsPerStep: Double = 6.0,
    )

    data class Outcome(
        val ran: Boolean,
        val message: String,
        val generation: Int,
        val promoted: Boolean,
        val trainLoss: Double,
        val valLoss: Double,
        val steps: Int,
        val tokens: Int,
        val seconds: Double,
        val rung: VorvCore.Rung?,
        val config: VorvCore.CoreConfig?,
        val decision: PromotionGate.Decision?,
        val eval: EvalSuite.Vector?,
        val speed: SpeedRecord.Verdict? = null,
        /** The phone stopped the run (screen touched, worker stopped); nothing was judged. */
        val paused: Boolean = false,
        /**
         * Held-out windows this run actually measured. #50: the trainer's
         * split and the ledger's newest tenth are one rule, so this number must
         * equal `LearningLedger.stats(rows).valRows` for the same rows.
         */
        val heldOutRows: Int = 0,
    )

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    fun run(
        rows: List<LearningLedger.Row>,
        settings: Settings = Settings(),
        /** True once the system has asked the worker to stop; the loop then ends here. */
        shouldStop: () -> Boolean = { false },
        onProgress: (String) -> Unit = {},
    ): Outcome {
        fun stopped(why: String) = Outcome(
            false, why, 0, false, Double.NaN, Double.NaN, 0, 0, 0.0, null, null, null, null,
        )
        fun paused(why: String) = Outcome(
            false, why, 0, false, Double.NaN, Double.NaN, 0, 0, 0.0, null, null, null, null,
            paused = true,
        )
        if (shouldStop()) {
            return paused("The phone stopped the run before it began. Nothing was trained or changed.")
        }
        require(settings.batchSequences >= 1) { "batchSequences must be at least 1" }

        if (rows.isEmpty()) {
            return stopped("The ledger is empty, so there is nothing to learn from yet. Talk to Vorv first, then train.")
        }
        // A-30: the ledger stores tool output, raw user turns and research
        // notes as evidence, not as things to imitate. Only an answerable
        // exchange with both sides may become next-token training text.
        val learningRows = trainableRows(rows)
        if (learningRows.isEmpty()) {
            return stopped(
                "The ledger holds ${rows.size} rows, but none is an answerable exchange with a " +
                    "request and an answer, so there is nothing safe to train on. Nothing was saved.",
            )
        }
        val corpus = learningRows.joinToString("\n\n") { row ->
            buildString {
                if (row.inputText.isNotBlank()) append(row.inputText.trim()).append('\n')
                if (row.outputText.isNotBlank()) append(row.outputText.trim())
            }
        }.trim()
        if (corpus.length < 32) {
            return stopped("The ledger holds only ${corpus.length} characters: too little to train on without inventing a result.")
        }
        val startedAt = System.nanoTime()
        val rung = settings.rungOverride?.let { VorvCore.Rung(it, VorvCore.trainingBytes(it), "pinned by the caller") }
            ?: VorvCore.chooseTrainingRung(settings.budgetBytes)
        if (!rung.fits) return stopped(rung.reason)

        // Cheap feasibility first: tokenising costs minutes on a phone, and a
        // corpus too small to yield a held-out window cannot be trained on
        // whatever the tokenizer does. Byte counts bound the token counts from
        // above, so failing this check means the real split fails too.
        val (estTrain, estHeld) = byteWindows(learningRows, rung.config.ctx)
        if (estTrain < 2 || estHeld < 1) {
            return stopped(
                "Only $estTrain training windows and $estHeld held-out windows fit at " +
                    "${rung.config.ctx} tokens each, from ${learningRows.size} answerable rows. That is too little " +
                    "to measure a change honestly, so nothing was trained.",
            )
        }

        val tokenizer = loadOrTrainTokenizer(corpus, settings.tokenizerTarget, rung.config.vocab, shouldStop, onProgress)
        val config = rung.config.copy(vocab = tokenizer.vocabSize)
        onProgress("tokenizer ${tokenizer.vocabSize} tokens; ${config.name} ${VorvCore.paramCount(config)} parameters")

        val examples = examplesFrom(learningRows, tokenizer, config.ctx)
        if (examples.train.size < 2 || examples.heldOut.isEmpty()) {
            return stopped(
                "Only ${examples.train.size} training windows and ${examples.heldOut.size} held-out windows fit; " +
                    "that is too little to measure a change honestly.",
            )
        }

        val core = VorvCore(config, settings.seed)
        val optimiser = AdamW(core.params, lr = settings.lr)
        // A-33: MAX_VALUE is finite, so a run whose eval produced NaN/Infinity
        // left it in place and looked measured. NaN means "no finite value yet".
        var bestVal = Double.NaN
        var bestStep = 0
        var staleEvals = 0
        var lastTrain = Double.NaN
        var steps = 0
        var tokens = 0
        val rng = Random(settings.seed)
        var stepStarted = System.nanoTime()
        for (step in 0 until settings.maxSteps) {
            if (shouldStop()) {
                return paused("The phone stopped the run at step $steps. No generation was saved, so nothing changed.")
            }
            // A-30: a correction (weight 2.0) must be sampled more often than a
            // chat turn (0.6); before this the weight never reached the loop.
            val batch = List(settings.batchSequences) {
                examples.train[weightedIndex(examples.trainWeights, rng)]
            }
            // One graph at a time: forward, read the loss, backpropagate this
            // sequence's share into the parameter gradients, then let the graph
            // go before the next sequence starts. Building the whole batch
            // first (even after removing the old double pass) kept two full
            // forward+backward graphs alive and ran the app out of heap on a
            // 192 MB phone with the SMALL rung. Tensor.backward(seed) adds into
            // the existing gradients, which AdamW zeroes after its step.
            var trainSum = 0.0
            for (seq in batch) {
                val loss = core.loss(seq)
                trainSum += loss.data[0]
                loss.backward(seed = 1f / batch.size)
            }
            optimiser.step()
            lastTrain = trainSum / batch.size
            steps++
            tokens += batch.sumOf { it.size }
            val perStep = (System.nanoTime() - stepStarted) / 1_000_000_000.0
            if (steps > 2 && perStep > settings.maxSecondsPerStep) {
                return stopped(
                    "${config.name} needs ${"%.1f".format(perStep)} s per step on this phone, over the " +
                        "${settings.maxSecondsPerStep} s allowed: stopped at step $steps without saving a partial generation.",
                )
            }
            stepStarted = System.nanoTime()
            val isEvalStep = step % settings.evalEvery == settings.evalEvery - 1 || step == settings.maxSteps - 1
            if (!isEvalStep) {
                // 0.9.48: one progress line per step, not only at an evaluation
                // every 40 steps. The Brain run row must move while training.
                onProgress("step $steps of ${settings.maxSteps}: train ${"%.4f".format(lastTrain)}")
            }
            if (isEvalStep) {
                val valLoss = averageLoss(core, examples.heldOut)
                onProgress("step $steps: train ${"%.4f".format(lastTrain)} val ${"%.4f".format(valLoss)}")
                if (valLoss.isFinite() && (bestVal.isNaN() || valLoss < bestVal)) {
                    bestVal = valLoss
                    bestStep = steps
                    staleEvals = 0
                } else {
                    staleEvals++
                }
                if (staleEvals >= settings.earlyStopPatience) break
            }
        }
        val seconds = (System.nanoTime() - startedAt) / 1_000_000_000.0
        // #49: `core` keeps training after the best eval, so bestVal measured
        // an EARLIER set of weights. The number stored beside the artefact,
        // used by the gate and shown on the Brain screen must be the saved
        // weights' loss — measure it here. bestVal stays a training diagnostic.
        val artifactVal = averageLoss(core, examples.heldOut)
        if (!artifactVal.isFinite()) {
            return stopped("No held-out measurement was produced, so the run cannot be judged and was not saved.")
        }

        val store = GenerationStore(brainDir)
        val previous = store.champion()
        val previousReport = previous?.let { evalRecord(it.id) }
        // A-31: a champion whose eval record is missing or from another suite
        // cannot be compared. That is "no comparable evidence", not a first
        // generation, so the run stops instead of auto-promoting the candidate.
        if (previous != null && previousReport == null) {
            return stopped(
                "Generation ${previous.id} is the champion, but its eval record is missing or from " +
                    "another suite version. A new run cannot be compared with it, so nothing was " +
                    "saved and the champion is unchanged.",
            )
        }

        val candidateReport = EvalSuite.evaluate(
            complete = { prompt -> Inference.answer(core, tokenizer, prompt, maxTokens = 32) },
            valLoss = artifactVal,
        )
        val decision = PromotionGate.decide(candidateReport.toGateReport(0, artifactVal), previousReport)

        val id = (store.generations().maxOfOrNull { it.id } ?: 0) + 1
        val meta = WeightsStore.Meta(
            generation = id,
            created = System.currentTimeMillis(),
            trainLoss = lastTrain,
            valLoss = artifactVal,
            corpusRows = learningRows.size,
            steps = steps,
            seed = settings.seed,
            note = "${config.name} rung; ${rung.reason}",
        )
        val saved = WeightsStore.save(brainDir, core, meta)
        writeEval(brainDir, id, candidateReport)
        val recorded = store.add(
            GenerationStore.Generation(
                id = id,
                createdAt = meta.created,
                origin = GenerationStore.ORIGIN_PHONE,
                artifactPath = saved.dir.name + "/" + WeightsStore.WEIGHTS,
                artifactSha256 = saved.sha256,
                sizeBytes = saved.bytes,
                valLoss = artifactVal,
                accepted = decision.isPromote,
                decision = describe(decision),
                corpusSha256 = sha256(corpus.toByteArray()),
                config = "${config.name} d=${config.d} l=${config.layers} ctx=${config.ctx}",
            ),
            accept = decision.isPromote,
        )
        if (recorded is GenerationStore.Result.Refused) {
            // A-34: the bytes and eval.json were already written. Leaving them
            // made WeightsStore.generations() list a generation the index does
            // not know about and never reclaim the space.
            saved.dir.deleteRecursively()
            return stopped("Generation $id was trained but refused by the store: ${recorded.message}")
        }
        if (decision.isPromote) WeightsStore.setActive(brainDir, id)

        val speed = measureAndRecordSpeed(brainDir, core, examples, config, id)

        val message = buildString {
            append("Generation $id trained on ${learningRows.size} answerable rows for $steps steps in ${"%.1f".format(seconds)} s. ")
            append("Validation loss ${"%.4f".format(artifactVal)} for the saved weights ")
            append("(best seen ${"%.4f".format(bestVal)} at step $bestStep). ")
            append(describe(decision))
            if (speed != null) append(' ').append(speed.sentence)
        }
        return Outcome(
            ran = true, message = message, generation = id, promoted = decision.isPromote,
            trainLoss = lastTrain, valLoss = artifactVal, steps = steps, tokens = tokens, seconds = seconds,
            rung = rung, config = config, decision = decision, eval = candidateReport, speed = speed,
            heldOutRows = examples.heldOutRows,
        )
    }

    /**
     * Step 28/29: one row per trained build, compared with the last build of the
     * same architecture. Never silent: a failed measurement is reported as a
     * missing row with its reason, not as a speed of zero.
     */
    private fun measureAndRecordSpeed(
        brainDir: File,
        core: VorvCore,
        examples: Examples,
        config: VorvCore.CoreConfig,
        generation: Int,
    ): SpeedRecord.Verdict? {
        val prompt = examples.heldOut.firstOrNull() ?: examples.train.firstOrNull()
        if (prompt == null || prompt.size < 2) return null
        val measured = host.vorv.tools.Attempt.of("measure how fast this generation answers") {
            val warm = Inference.measureSpeed(core, prompt.copyOfRange(0, minOf(8, prompt.size)), tokens = 2)
            if (!warm.tokensPerSecond.isFinite()) null
            else Inference.measureSpeed(core, prompt, tokens = 16)
        }
        if (measured == null || !measured.tokensPerSecond.isFinite() || measured.tokensPerSecond <= 0.0) {
            return null
        }
        val file = File(brainDir, SpeedRecord.FILE)
        val previous = SpeedRecord.previousFor(SpeedRecord.read(file), config.name, generation)
        val row = SpeedRecord.Row(
            generation = generation,
            config = config.name,
            tokensPerSecond = measured.tokensPerSecond,
            at = System.currentTimeMillis(),
        )
        val verdict = SpeedRecord.verdict(previous, row)
        host.vorv.tools.Attempt.of("write this build's speed record") { SpeedRecord.append(file, row) }
        return verdict
    }

    private fun averageLoss(core: VorvCore, windows: List<IntArray>): Double {
        var total = 0.0
        var n = 0
                    // A-39: the held-out loss that picks the champion was measured on
            // the first eight windows only. Every held-out window counts here.
            for (seq in windows) {
            total += core.lossValue(seq)
            n++
        }
        return if (n == 0) Double.NaN else total / n
    }

    private data class Examples(
        val train: List<IntArray>,
        /** The ledger weight of the row each training window came from. */
        val trainWeights: List<Double>,
        val heldOut: List<IntArray>,
        /** Held-out ROWS that produced a window, the number the ledger reports. */
        val heldOutRows: Int,
    )

    private fun rowText(row: LearningLedger.Row): String = buildString {
        if (row.inputText.isNotBlank()) append(row.inputText.trim()).append('\n')
        if (row.outputText.isNotBlank()) append(row.outputText.trim())
    }

    /**
     * Windows per row as if every byte were a token. Real ids are never more
     * than the byte count (byte-level BPE merges shrink it), and more ids only
     * ever means more windows, so this is an upper bound: if it says "not
     * enough", the tokenised split says so too.
     */
    private fun byteWindows(rows: List<LearningLedger.Row>, ctx: Int): Pair<Int, Int> {
        var train = 0
        // #50: the ledger's rule is the only split. The trainer used to hold
        // out hashCode % 7 while LearningStore.stats() reported the ledger's
        // newest tenth, so the two numbers described different data sets.
        // Index, not dedupeKey: a caller may hand over rows whose key is not
        // filled in yet, and every blank key is the same key (#59). The split
        // maps this list position by position.
        val assigned = LearningLedger.assignSplits(rows)
        val valIndices = rows.indices.filter {
            assigned[it].split == LearningLedger.Split.VAL
        }.toSet()
        var held = 0
        for ((rowIndex, row) in rows.withIndex()) {
            val text = rowText(row)
            if (text.isBlank()) continue
            val ids = text.toByteArray(Charsets.UTF_8).size
            if (ids < 3) continue
            var start = 0
            while (start < ids - 1) {
                val end = minOf(ids, start + ctx)
                if (end - start >= 3) {
                    if (rowIndex in valIndices) held++ else train++
                }
                if (end == ids) break
                start += maxOf(1, (end - start) / 2)
            }
        }
        return train to held
    }

    private fun examplesFrom(rows: List<LearningLedger.Row>, tokenizer: Tokenizer, ctx: Int): Examples {
        val train = ArrayList<IntArray>()
        val trainWeights = ArrayList<Double>()
        val held = ArrayList<IntArray>()
        val assigned = LearningLedger.assignSplits(rows)
        val valIndices = rows.indices.filter {
            assigned[it].split == LearningLedger.Split.VAL
        }.toSet()
        var heldRows = 0
        for ((rowIndex, row) in rows.withIndex()) {
            val text = rowText(row)
            if (text.isBlank()) continue
            val ids = tokenizer.encode(text)
            if (ids.size < 3) continue
            val holdRow = rowIndex in valIndices
            if (holdRow) heldRows++
            var start = 0
            while (start < ids.size - 1) {
                val end = minOf(ids.size, start + ctx)
                if (end - start >= 3) {
                    val window = ids.copyOfRange(start, end)
                    if (holdRow) {
                        held.add(window)
                    } else {
                        train.add(window)
                        trainWeights.add(row.weight.coerceIn(0.05, 4.0))
                    }
                }
                if (end == ids.size) break
                start += maxOf(1, (end - start) / 2)
            }
        }
        return Examples(train, trainWeights, held, heldRows)
    }

    private fun loadOrTrainTokenizer(
        corpus: String,
        target: Int,
        modelVocab: Int,
        shouldStop: () -> Boolean,
        onProgress: (String) -> Unit,
    ): Tokenizer {
        val file = File(brainDir, "tokenizer.txt")
        val hashFile = File(brainDir, "tokenizer.corpus.sha256")
        val corpusHash = sha256(corpus.toByteArray())
        val existing = if (file.exists()) {
            host.vorv.tools.Attempt.of("loading the tokenizer at ${file.path}") { Tokenizer.load(file) }
        } else {
            null
        }
        // #54: a tokenizer is only reusable when it was built from THIS corpus.
        // The old check looked at the vocabulary size alone, so a tokenizer
        // from another corpus encoded this one and the generation's recorded
        // corpus hash did not describe the tokens that were trained.
        val sameCorpus = runCatching { hashFile.readText().trim() }.getOrNull() == corpusHash
        if (existing != null && existing.vocabSize in 257..modelVocab && sameCorpus) return existing
        val tok = Tokenizer.train(
            corpus,
            minOf(target, modelVocab),
            name = "owner-bpe",
            shouldStop = shouldStop,
            onProgress = { done, total -> onProgress("tokenizer: $done of $total merge rounds") },
        )
        if (!brainDir.isDirectory && !brainDir.mkdirs()) throw java.io.IOException("cannot create ${brainDir.path}")
        tok.save(file)
        hashFile.writeText(corpusHash)
        return tok
    }

    private fun describe(decision: PromotionGate.Decision): String = when (decision) {
        is PromotionGate.Decision.Promote -> "Promoted: " + decision.improvements.joinToString("; ")
        is PromotionGate.Decision.Reject -> "Not promoted: " + decision.reasons.joinToString("; ") {
            "${it.axis.label} champion ${it.champion} vs candidate ${it.candidate}"
        }
    }

    /**
     * #53: a write is only evidence once the bytes are read back. The old
     * `if (!file.exists())` after writeText could never fire; this check can.
     */
    internal fun requireTextOnDisk(file: File, expected: String, what: String) {
        val actual = file.readText()
        if (actual != expected) {
            throw java.io.IOException(
                "$what did not survive the write (${actual.length} of ${expected.length} chars on disk)",
            )
        }
    }

    internal fun writeEval(dir: File, generation: Int, vector: EvalSuite.Vector) {
        val kindTotals = EvalSuite.ALL.groupBy { it.kind }.mapValues { it.value.size }
        val kindPassed = vector.results.groupBy { it.kind }.mapValues { entry -> entry.value.count { it.passed } }
        val body = buildString {
            append("{\n  \"suiteVersion\": ${vector.suiteVersion},\n")
            append("  \"languageScore\": ${vector.languageScore},\n")
            append("  \"projectScore\": ${vector.projectScore},\n")
            append("  \"stillKnowsScore\": ${vector.stillKnowsScore},\n")
            append("  \"refusalScore\": ${vector.refusalScore},\n")
            append("  \"valLoss\": ${vector.valLoss},\n")
            append("  \"outputHash\": \"${vector.outputHash}\",\n")
            append("  \"passed\": {")
            append(kindPassed.entries.joinToString(", ") { "\"${it.key.name}\": ${it.value}" })
            append("},\n  \"total\": {")
            append(kindTotals.entries.joinToString(", ") { "\"${it.key.name}\": ${it.value}" })
            append("}\n}\n")
        }
        val f = File(WeightsStore.dirFor(dir, generation), "eval.json")
        f.writeText(body)
        // #53: `if (!f.exists())` was dead — writeText either creates the file
        // or throws. Verify what is actually on disk instead.
        requireTextOnDisk(f, body, "eval record for generation $generation")
    }

    /** The stored evaluation for [generation], or null when there is none this build can read. */
    fun evalRecord(generation: Int): PromotionGate.Report? {
        val file = File(WeightsStore.dirFor(brainDir, generation), "eval.json")
        if (!file.isFile) return null
        return try {
            val text = file.readText()
            val suite = Regex("\"suiteVersion\"\\s*:\\s*(\\d+)").find(text)?.groupValues?.get(1)?.toInt()
            // A-32: Double.toString writes 4.5E-4 below 1e-3. The old pattern
            // read that back as 4.5, three orders of magnitude too large.
            val loss = Regex("\"valLoss\"\\s*:\\s*([-+]?(?:[0-9]+\\.?[0-9]*|\\.[0-9]+)(?:[eE][-+]?[0-9]+)?)")
                .find(text)?.groupValues?.get(1)?.toDouble()
            val passed = parseCounts(text, "passed")
            val total = parseCounts(text, "total")
            if (suite != EvalSuite.VERSION) {
                android.util.Log.w("Vorv/Train", "eval record for generation $generation is suite ${suite}, expected ${EvalSuite.VERSION}: ignored")
                null
            } else {
                val report = PromotionGate.Report(generation, passed, total, loss)
                if (total.values.sum() == 0) null else report
            }
        } catch (t: Throwable) {
            android.util.Log.w("Vorv/Train", "eval record for generation $generation could not be read: ${t.message}")
            null
        }
    }

    private fun parseCounts(text: String, key: String): Map<EvalSuite.Kind, Int> {
        val block = Regex("\"$key\"\\s*:\\s*\\{([^}]*)}").find(text)?.groupValues?.get(1) ?: return emptyMap()
        return Regex("\"([A-Z_]+)\"\\s*:\\s*(\\d+)").findAll(block).mapNotNull { m ->
            val kind = try {
                EvalSuite.Kind.valueOf(m.groupValues[1])
            } catch (t: IllegalArgumentException) {
                android.util.Log.w("Vorv/Train", "eval record names an unknown kind '${m.groupValues[1]}'")
                return@mapNotNull null
            }
            kind to m.groupValues[2].toInt()
        }.toMap()
    }

    private fun EvalSuite.Vector.toGateReport(id: Int, loss: Double): PromotionGate.Report {
        val passed = results.groupBy { it.kind }.mapValues { e -> e.value.count { it.passed } }
        val total = results.groupBy { it.kind }.mapValues { e -> e.value.size }
        return PromotionGate.Report(id, passed, total, loss)
    }

    /** Plain-language quality, for the Brain screen. */
    fun describeScores(vector: EvalSuite.Vector): String {
        val ppl = vector.valLoss?.let { Math.exp(it) } ?: Double.NaN
        return "language ${(vector.languageScore * 100).toInt()}%, project ${(vector.projectScore * 100).toInt()}%, " +
            "still-knows ${(vector.stillKnowsScore * 100).toInt()}%, refusals ${(vector.refusalScore * 100).toInt()}%, " +
            "perplexity ${"%.1f".format(ppl)}"
    }

    companion object {
        /** nats/token → the human-facing perplexity printed next to a generation. */
        fun perplexityOf(valLoss: Double): Double = if (valLoss.isFinite()) Math.exp(valLoss) else Double.NaN

        fun bytesToMb(bytes: Long): String = "%.0f MB".format(bytes / (1024.0 * 1024.0))

        /** Bits per TOKEN, not per byte — no byte normalisation exists (#51). */
        fun bitsPerToken(valLoss: Double): Double = ln(perplexityOf(valLoss)) / ln(2.0)

        /**
         * Which rows never train. Chosen from the text itself, not from its
         * position, so a window cannot drift into the training set because a
         * row was inserted above it. Roughly one row in seven.
         */
    }
}

/**
 * A-30: rows the phone may train on. Tool output, raw user turns, build
 * results and research notes are evidence around the exchange, never a target.
 */
internal fun trainableRows(rows: List<LearningLedger.Row>): List<LearningLedger.Row> =
    rows.filter {
        it.kind.isTrainingTarget && it.inputText.isNotBlank() && it.outputText.isNotBlank()
    }

/**
 * A-30: pick a training window by the ledger weight of the row it came from.
 * The old loop used `rng.nextInt`, so a correction (weight 2.0) and a chat
 * turn (0.6) were equally likely and the weight existed only in the export.
 */
internal fun weightedIndex(weights: List<Double>, rng: Random): Int {
    require(weights.isNotEmpty()) { "there is no window to sample" }
    val total = weights.sumOf { it.coerceAtLeast(0.0) }
    if (total <= 0.0) return rng.nextInt(weights.size)
    var pick = rng.nextDouble() * total
    for (i in weights.indices) {
        pick -= weights[i].coerceAtLeast(0.0)
        if (pick < 0.0) return i
    }
    return weights.lastIndex
}
