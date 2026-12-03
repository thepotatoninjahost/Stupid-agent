package host.vorv.brain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import kotlin.io.path.createTempDirectory

/**
 * #20: the brain is the only copy of what the phone has learned, and it used
 * to be rewritten in place. The claim pinned here is not "the save is fast" but
 * "a save that cannot finish leaves the previous brain readable".
 */
class CharBrainSaveTest {

    private val text = "vorv writes the code and the code runs. "

    private fun trained(file: File): CharBrain {
        val brain = CharBrain(CharBrain.vocabularyOf(text))
        brain.train(text + text, steps = 25, seed = 4)
        brain.save(file)
        return brain
    }

    @Test
    fun `a save that cannot stage leaves the previous brain intact`() {
        val dir = createTempDirectory("brain-atomic").toFile()
        val file = File(dir, "brain.txt")
        val before = trained(file)
        assertNotNull("the first save must produce a readable brain", CharBrain.load(file))

        // Something occupies the staging path, so the new bytes cannot be
        // written at all. The live file must not be opened for writing.
        assertTrue(File(dir, "brain.txt.part").mkdirs())

        assertThrows("a save that cannot stage must fail", IOException::class.java) {
            before.save(file)
        }

        val after = CharBrain.load(file)
        assertNotNull("the previous brain must survive a failed save", after)
        assertEquals(before.vocab, after!!.vocab)
        assertEquals(before.params.map { it.data }, after.params.map { it.data })
        assertFalse("the failed save must clean up its staging path", File(dir, "brain.txt.part").exists())
    }

    @Test
    fun `a completed save replaces the file and leaves no staging file behind`() {
        val dir = createTempDirectory("brain-atomic-ok").toFile()
        val file = File(dir, "brain.txt")
        val first = trained(file)
        val second = CharBrain(CharBrain.vocabularyOf("other text entirely"))
        second.train("other text entirely other text entirely", steps = 15, seed = 8)
        second.save(file)

        val loaded = CharBrain.load(file)
        assertNotNull(loaded)
        assertEquals(second.vocab, loaded!!.vocab)
        assertEquals(second.params.map { it.data }, loaded.params.map { it.data })
        assertEquals(second.generate("other", 8), loaded.generate("other", 8))
        assertFalse("a completed save must not leave a part file", File(dir, "brain.txt.part").exists())
        assertTrue("the first brain must have been replaced", first.vocab != loaded.vocab)
    }
}
