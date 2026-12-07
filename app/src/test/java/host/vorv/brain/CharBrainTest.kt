package host.vorv.brain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.random.Random

/**
 * These are the tests that make the claim "it learns" checkable. If the loss
 * does not fall, or the weights are not really written and read back, the
 * claim is decoration and these fail.
 */
class CharBrainTest {

    private val text = "vorv writes the code and the code runs. " +
        "vorv writes the code and the code runs. " +
        "vorv fixes the code and the code runs. "

    @Test
    fun `loss falls when it trains on repeated text`() {
        val brain = CharBrain(CharBrain.vocabularyOf(text))
        val report = brain.train(text, steps = 800, learningRate = 0.05, seed = 7)
        println(report.sentence() + " params=" + brain.parameterCount)
        assertTrue("loss went ${report.firstLoss} -> ${report.lastLoss}", report.improved)
        assertTrue("loss must fall meaningfully, not by noise: ${report.firstLoss} -> ${report.lastLoss}",
            report.lastLoss < report.firstLoss * 0.75)
    }

    @Test
    fun `weights are real numbers that change`() {
        val brain = CharBrain(CharBrain.vocabularyOf(text))
        val before = brain.params.map { it.data }.toDoubleArray()
        brain.train(text, steps = 60, seed = 3)
        val after = brain.params.map { it.data }
        val changed = before.indices.count { before[it] != after[it] }
        assertTrue("at least a third of the ${before.size} weights should move, moved $changed", changed > before.size / 3)
        assertTrue("no weight may become NaN", after.none { it.isNaN() || it.isInfinite() })
    }

    @Test
    fun `saved weights reload and predict identically`() {
        val dir = createTempDirectory("brain").toFile()
        val brain = CharBrain(CharBrain.vocabularyOf(text))
        brain.train(text, steps = 40, seed = 5)
        val file = File(dir, "brain.txt")
        brain.save(file)
        val loaded = CharBrain.load(file)
        assertTrue("the file must load", loaded != null)
        assertEquals(brain.params.size, loaded!!.params.size)
        assertEquals(brain.generate("vor", 12), loaded.generate("vor", 12))
    }

    @Test
    fun `a vocabulary with a newline survives a save and load`() {
        // Training text is the user's own notes and code, so it has newlines in
        // it. Format 1 wrote the characters raw on one line, so the reload read
        // a truncated vocabulary and every weight from the wrong line — the
        // brain came back as null and the tool quietly started over.
        val prose = "line one\nline two\nline three\n"
        val brain = CharBrain(CharBrain.vocabularyOf(prose))
        brain.train(prose + prose, steps = 30, seed = 11)
        val file = File(createTempDirectory("brain-nl").toFile(), "brain.txt")
        brain.save(file)

        val loaded = CharBrain.load(file)
        assertTrue("a brain trained on multi-line text must reload", loaded != null)
        assertEquals(brain.vocab, loaded!!.vocab)
        assertEquals(brain.params.map { it.data }, loaded.params.map { it.data })
        assertEquals(brain.generate("line", 10), loaded.generate("line", 10))
    }

    // A-20: the old draw bound `size - context - 1` excluded the window that
    // predicts the final character, so that character was never a target.
    @Test
    fun `training can learn the last character of the corpus`() {
        val brain = CharBrain(
            CharBrain.vocabularyOf("abc"), context = 1, dim = 2, hidden = 3, random = Random(1),
        )
        // Start from zero so the only non-zero output is what training put
        // there; a random head could hide the missing target.
        brain.params.forEach { it.data = 0.0 }
        brain.train("abc", steps = 3_000, learningRate = 0.1, seed = 2)

        assertEquals(
            "with the last window trainable, 'b' must lead to 'c'",
            "bc",
            brain.generate("b", 1),
        )
    }

    // A-19: a long seed must condition on the characters just before the
    // continuation, not on its opening characters.
    @Test
    fun `generation from a long seed uses the end of the seed`() {
        val brain = CharBrain(
            CharBrain.vocabularyOf("abc"), context = 2, dim = 2, hidden = 3, random = Random(1),
        )
        brain.params.forEach { it.data = 0.0 }
        brain.train("abcabcabcabc", steps = 4_000, learningRate = 0.1, seed = 3)

        assertEquals(
            "the last two seed characters are 'ab', so the next one is 'c'",
            "zzabc",
            brain.generate("zzab", 1),
        )
    }

    @Test
    fun `generation stays inside the vocabulary it learned`() {
        val brain = CharBrain(CharBrain.vocabularyOf(text))
        brain.train(text, steps = 80, seed = 9)
        val out = brain.generate("vorv ", 40)
        assertTrue("nothing generated", out.length > 5)
        assertTrue("produced a character it never learned: '$out'", out.all { it in brain.vocab })
        // A-108: `generate` appends vocab[best] by construction, so "all in
        // vocab" alone proves nothing about the continuation. Pin its length
        // and that no padding (the NUL slot) was appended.
        val continuation = out.removePrefix("vorv ")
        assertEquals("one character per requested step", 40, continuation.length)
        assertFalse("padding leaked into '$out'", continuation.contains('\u0000'))
    }

    @Test
    fun `cross entropy gradient matches a numerical derivative`() {
        val brain = CharBrain(CharBrain.vocabularyOf("ab"), context = 1, dim = 2, hidden = 3, random = Random(5))
        // Deterministic, distinct weights so the check is not fooled by symmetry.
        brain.params.forEachIndexed { i, v -> v.data = 0.1 + i * 0.013 }
        val window = intArrayOf(1)
        val target = 2

        fun loss(): Double = brain.crossEntropy(window, target).data

        val lossValue = loss()
        brain.params.forEach { it.grad = 0.0 }
        brain.crossEntropy(window, target).backward()

        val eps = 1e-5
        brain.params.forEachIndexed { i, p ->
            val original = p.data
            p.data = original + eps
            val plus = loss()
            p.data = original - eps
            val minus = loss()
            p.data = original
            val numeric = (plus - minus) / (2 * eps)
            assertEquals("param $i: analytic ${p.grad} vs numeric $numeric (loss $lossValue)", numeric, p.grad, 1e-4)
        }
    }

    @Test
    fun `zero training steps is refused instead of reporting NaN`() {
        val brain = CharBrain(CharBrain.vocabularyOf(text))
        assertThrows("training nothing must not print NaN", IllegalArgumentException::class.java) {
            brain.train(text, steps = 0)
        }
    }

    @Test
    fun `generation never emits the padding character`() {
        val brain = CharBrain(CharBrain.vocabularyOf("abcabcabc"))
        // Make padding the highest-scoring output; the old argmax emitted it.
        brain.params[brain.params.size - brain.vocab.size].data = 1_000.0
        val out = brain.generate("a", 5)
        assertFalse("padding leaked into '$out'", out.contains('\u0000'))
    }

    @Test
    fun `an unknown character is mapped to padding, never a crash`() {
        val brain = CharBrain(CharBrain.vocabularyOf("abcabcabc"))
        brain.train("abcabcabcabcabcabcabcabc", steps = 10)
        val out = brain.generate("zzz", 5)
        // A-108: isNotEmpty() also passes when every step appends padding.
        assertEquals("seed plus five steps", 8, out.length)
        assertFalse("an unknown seed must not make the model emit NUL", out.contains('\u0000'))
    }
}
