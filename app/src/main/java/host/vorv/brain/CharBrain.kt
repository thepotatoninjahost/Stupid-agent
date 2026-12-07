package host.vorv.brain

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.random.Random

/**
 * A small character model with weights that actually change on this device.
 *
 * Shape: a context of [CONTEXT] characters is looked up in an embedding table,
 * concatenated, passed through one tanh hidden layer, and projected to one
 * score per character in the vocabulary. Training is cross-entropy over the
 * next character, gradients from [Value.backward], plain SGD.
 *
 * Why this shape and not a transformer: the point is a model whose weights can
 * be trained here, at a speed a phone tolerates, and whose learning can be
 * inspected and proved. A ~6 000 parameter model learns the patterns in the
 * text it is given — the user's own notes, code and corrections — and after
 * training it predicts them back. It will not write novel programs: that is
 * what the cloud model is for, and saying otherwise would be a lie.
 */
class CharBrain(
    val vocab: List<Char>,
    private val context: Int = CONTEXT,
    private val dim: Int = DIM,
    private val hidden: Int = HIDDEN,
    private val random: Random = Random(0),
) {
    companion object {
        const val CONTEXT = 8
        const val DIM = 12
        const val HIDDEN = 24
        const val HEADER = "vorv-brain"
        /** 1 wrote the vocabulary as raw characters (breaks on a newline); 2 as char codes. */
        const val FORMAT = 2
        /** Unseen characters map here, so training never throws on new input. */
        const val UNKNOWN = 0

        /** Serialises writers: the staged part file has a fixed name next to its target. */
        private val saveLock = Any()

        /**
         * Publishes a fully written part file over [target] with one rename.
         *
         * Oracle's `Files.move` javadoc, `ATOMIC_MOVE`: "The move is performed
         * as an atomic file system operation and all other options are
         * ignored." Its `REPLACE_EXISTING` note: "If the target file exists,
         * then the target file is replaced". `FileDescriptor.sync`: "Force all
         * system buffers to synchronize with the underlying device."
         */
        private fun replaceAtomically(part: File, target: File) {
            try {
                Files.move(
                    part.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (e: AtomicMoveNotSupportedException) {
                // Falling back to a copy would reintroduce the window this
                // exists to close, so refuse and leave the old file in place.
                throw IOException(
                    "cannot atomically replace ${target.path}; the previous brain is unchanged", e,
                )
            }
        }

        fun vocabularyOf(text: String): List<Char> = (listOf('\u0000') + text.toList().distinct().sorted()).toList()

        /**
         * Reads a brain file: the model, nothing at all, or damage. Damage is
         * its own answer, because "no brain yet" and "the trained brain is
         * unreadable" must not lead to the same action — the second must never
         * be silently replaced.
         */
        fun read(file: File): Read {
            if (!file.exists()) return Read.Absent
            return try {
                Read.Loaded(parse(file))
            } catch (e: Exception) {
                Read.Corrupt(e.message ?: e::class.java.simpleName)
            }
        }

        /** The model, or null only when there is no file. A damaged file throws. */
        fun load(file: File): CharBrain? = when (val read = read(file)) {
            is Read.Loaded -> read.brain
            Read.Absent -> null
            is Read.Corrupt -> throw IOException("${file.path} is damaged: ${read.reason}")
        }

        private fun parse(file: File): CharBrain {
            val lines = file.readLines()
            require(lines.size >= 2) { "only ${lines.size} lines; the header and the vocabulary are missing" }
            val head = lines[0].trim().split(" ")
            require(head.size >= 5 && head[0] == HEADER) { "not a $HEADER file" }
            val format = head[1].toInt()
            val c = head[2].toInt(); val d = head[3].toInt(); val h = head[4].toInt()
            // A damaged header must not allocate an arbitrary model before the
            // line count can prove the weights are all there.
            require(c in 1..64 && d in 1..256 && h in 1..1024) {
                "context/dim/hidden out of range: $c/$d/$h"
            }
            // Format 1 wrote the characters raw, so a newline in the training
            // text split the vocabulary across lines and every weight below it
            // was read from the wrong line. Format 2 is char codes.
            val vocab: List<Char> = when (format) {
                1 -> lines[1].map { it }
                2 -> lines[1].split(',').filter { it.isNotBlank() }.map { it.trim().toInt().toChar() }
                else -> error("unknown brain format $format")
            }
            require(vocab.isNotEmpty()) { "the vocabulary is empty" }
            require(vocab.distinct().size == vocab.size) { "the vocabulary repeats a character" }
            val brain = CharBrain(vocab, c, d, h)
            // Without this check a truncated tail throws on the last weight and
            // the old runCatching turned it into "no brain".
            require(lines.size == 2 + brain.params.size) {
                "expected ${2 + brain.params.size} lines for ${brain.params.size} weights, found ${lines.size}"
            }
            brain.params.forEachIndexed { i, v ->
                val value = lines[2 + i].toDouble()
                require(value.isFinite()) { "weight $i is not a finite number" }
                v.data = value
            }
            return brain
        }
    }

    /** Embedding table, flattened: index (char * dim + d). */
    private val embed = List(vocab.size) { _ -> List(dim) { Value(random.nextDouble() * 0.2 - 0.1) } }
    private val w1 = List(context * dim) { _ -> List(hidden) { Value(random.nextDouble() * 0.2 - 0.1) } }
    private val b1 = List(hidden) { Value(0.0) }
    private val w2 = List(hidden) { _ -> List(vocab.size) { Value(random.nextDouble() * 0.2 - 0.1) } }
    private val b2 = List(vocab.size) { Value(0.0) }

    /** What a read of a brain file found. */
    sealed interface Read {
        data class Loaded(val brain: CharBrain) : Read
        object Absent : Read
        data class Corrupt(val reason: String) : Read
    }

    /** Every trainable number, in a fixed order, for the optimiser and for saving. */
    val params: List<Value> = buildList {
        embed.forEach { row -> addAll(row) }
        w1.forEach { row -> addAll(row) }
        addAll(b1)
        w2.forEach { row -> addAll(row) }
        addAll(b2)
    }

    val parameterCount: Int get() = params.size

    private fun indexOf(c: Char): Int = vocab.indexOf(c).takeIf { it >= 0 } ?: UNKNOWN

    private fun forward(window: IntArray): List<Value> {
        val x = ArrayList<Value>(context * dim)
        for (i in 0 until context) {
            val row = embed[window[i]]
            for (d in 0 until dim) x.add(row[d])
        }
        val pre = ArrayList<Value>(hidden)
        for (j in 0 until hidden) {
            var acc = b1[j]
            for (i in x.indices) acc = acc + x[i] * w1[i][j]
            pre.add(acc)
        }
        val h = pre.map { it.tanh() }
        val logits = ArrayList<Value>(vocab.size)
        for (k in vocab.indices) {
            var acc = b2[k]
            for (j in 0 until hidden) acc = acc + h[j] * w2[j][k]
            logits.add(acc)
        }
        return logits
    }

    /**
     * Cross-entropy: ln Σ exp(logit - max) - (logit_target - max).
     *
     * ln Z is built as Z * (1/Z) + (ln Z0 - 1), which has value ln Z0 and
     * gradient exactly 1/Z0. The previous form multiplied by ln Z0 as well, so
     * the graph computed ln(Z0)/Z0 — a gradient wrong by the factor ln(vocab)
     * on every normaliser term while the printed loss looked right (finding 19).
     */
    fun crossEntropy(window: IntArray, target: Int): Value {
        val logits = forward(window)
        val max = logits.maxOf { it.data }
        val shifted = logits.map { it + (-max) }
        var sum = Value(0.0)
        for (s in shifted) sum = sum + s.exp()
        val logSum = sum * (1.0 / sum.data) + (Math.log(sum.data) - 1.0)
        // logits are shifted by a constant, which cancels in the subtraction below
        return logSum - shifted[target]
    }

    /** One SGD step on one window. Returns the loss before the update. */
    fun trainStep(window: IntArray, target: Int, learningRate: Double): Double {
        val loss = crossEntropy(window, target)
        for (p in params) p.grad = 0.0
        loss.backward()
        for (p in params) {
            // Clipped: a single surprising window can otherwise throw the
            // weights far enough to diverge, which is exactly what happened
            // before this line existed.
            val g = p.grad.coerceIn(-1.0, 1.0)
            p.data -= learningRate * g
        }
        return loss.data
    }

    /**
     * Trains on [text] for [steps] windows drawn from it. Returns the loss of
     * the first and last step so the caller can see whether learning happened.
     */
    fun train(text: String, steps: Int, learningRate: Double = 0.02, seed: Long = 1): TrainingReport {
        require(steps > 0) { "steps must be at least 1; $steps would train nothing" }
        val ids = text.map { indexOf(it) }.toIntArray()
        require(ids.size > context + 1) { "need more than ${context + 1} characters to learn from" }
        val rng = Random(seed)
        var first = Double.NaN
        var last = Double.NaN
        var window = IntArray(context)
        repeat(steps) { step ->
            // A-20: the window that predicts the last character starts at
            // size - context - 1; the old bound excluded it, so the final
            // character of every corpus could never be a target.
            val start = rng.nextInt(ids.size - context)
            for (i in 0 until context) window[i] = ids[start + i]
            val target = ids[start + context]
            val loss = trainStep(window, target, learningRate)
            if (step == 0) first = loss
            last = loss
        }
        return TrainingReport(steps, first, last)
    }

    /** Greedy next-character prediction after [seed]; empty when the seed is unseen. */
    fun generate(seed: String, count: Int): String {
        if (params.size == 0) return ""
        val out = StringBuilder(seed)
        val ids = ArrayDeque<Int>(seed.map { indexOf(it) })
        while (ids.size < context) ids.addFirst(UNKNOWN)
        // A-19: a seed longer than the context must condition on its END, not
        // its opening characters. The old window took the first `context`
        // characters and ignored the text immediately before the continuation.
        while (ids.size > context) ids.removeFirst()
        repeat(count) {
            val window = IntArray(context) { i -> ids.elementAt(i) }
            val logits = forward(window)
            // The zero slot is padding, not text; the old argmax could append
            // a NUL into the generated string (finding 23).
            val best = logits.indices
                .filter { vocab[it] != Char(0) }
                .maxByOrNull { logits[it].data } ?: return out.toString()
            out.append(vocab[best])
            ids.removeFirst()
            ids.addLast(best)
        }
        return out.toString()
    }

    /**
     * Writes the brain through a sibling `.part` file that is synced and then
     * renamed over [file] in one step, so a kill, a full disk or a refused
     * rename leaves the previous brain readable instead of truncating the only
     * copy of the weights. Android's `AtomicFile` documents the same pattern:
     * "a file has been completely written and sync'd to disk before renaming
     * it to the original file."
     */
    /**
     * A copy of this brain whose vocabulary also covers [extra], keeping every
     * weight already learned. Weights are copied by character rather than by
     * index (a format-1 file's vocabulary is not sorted), and the new rows and
     * columns start at zero, so the old characters keep exactly the logits
     * they had before anything new is trained.
     *
     * This is what stops a training run on text with one unseen character from
     * replacing the user's whole model with a fresh one.
     */
    fun withVocabulary(extra: Collection<Char>): CharBrain {
        val merged = (vocab + extra).distinct().sorted()
        if (merged == vocab) return this
        val grown = CharBrain(merged, context, dim, hidden, random)
        for (p in grown.params) p.data = 0.0
        val oldAt = HashMap<Char, Int>(vocab.size)
        vocab.forEachIndexed { i, c -> oldAt[c] = i }
        val newAt = HashMap<Char, Int>(merged.size)
        merged.forEachIndexed { i, c -> newAt[c] = i }
        for ((c, oi) in oldAt) {
            val ni = newAt.getValue(c)
            for (d in 0 until dim) grown.embed[ni][d].data = embed[oi][d].data
        }
        w1.forEachIndexed { i, row -> row.forEachIndexed { j, v -> grown.w1[i][j].data = v.data } }
        b1.forEachIndexed { j, v -> grown.b1[j].data = v.data }
        w2.forEachIndexed { j, row ->
            row.forEachIndexed { k, v -> grown.w2[j][newAt.getValue(vocab[k])].data = v.data }
        }
        b2.forEachIndexed { k, v -> grown.b2[newAt.getValue(vocab[k])].data = v.data }
        return grown
    }

    fun save(file: File) = synchronized(saveLock) {
        file.parentFile?.mkdirs()
        val part = File(file.parentFile, "${file.name}.part")
        try {
            FileOutputStream(part).use { out ->
                out.write(encode().toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            replaceAtomically(part, file)
        } finally {
            // A failed save must not leave bytes that a later reader could
            // mistake for a brain.
            if (part.exists()) part.delete()
        }
    }

    /**
     * [save] plus a read-back before the live file is touched: the staged file
     * must load again as this vocabulary and parameter count, and only then is
     * it renamed over [file]. The tool that holds the user's only weights
     * publishes through this path, so a write that produced anything
     * unreadable leaves the previous brain in place instead of becoming the
     * next brain.
     */
    fun saveVerified(file: File) = synchronized(saveLock) {
        file.parentFile?.mkdirs()
        val stage = File(file.parentFile, "${file.name}.next")
        try {
            save(stage)
            val back = read(stage)
            require(back is Read.Loaded && back.brain.vocab == vocab && back.brain.params.size == params.size) {
                "the staged brain did not read back as the model that was trained"
            }
            replaceAtomically(stage, file)
        } finally {
            if (stage.exists()) stage.delete()
        }
    }

    private fun encode(): String {
        val sb = StringBuilder()
        sb.append("$HEADER $FORMAT $context $dim $hidden\n")
        sb.append(vocab.joinToString(",") { it.code.toString() }).append('\n')
        for (p in params) sb.append(p.data).append('\n')
        return sb.toString()
    }

    data class TrainingReport(val steps: Int, val firstLoss: Double, val lastLoss: Double) {
        val improved: Boolean get() = lastLoss < firstLoss
        fun sentence(): String =
            "trained $steps steps, loss ${"%.3f".format(firstLoss)} → ${"%.3f".format(lastLoss)} " +
                if (improved) "(it learned)" else "(no improvement — too little or too uniform data)"
    }
}
