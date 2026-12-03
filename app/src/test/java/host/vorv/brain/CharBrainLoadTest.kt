package host.vorv.brain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import kotlin.io.path.createTempDirectory

/**
 * #21: a truncated brain used to load as `null`, the same answer as "no brain
 * on this phone", so the next training run started a fresh model over weights
 * that were still on disk. The claim pinned here: a damaged file is reported
 * as damage, and never as absence.
 */
class CharBrainLoadTest {

    private val text = "vorv writes the code and the code runs. "

    private fun saved(file: File): CharBrain {
        val brain = CharBrain(CharBrain.vocabularyOf(text))
        brain.train(text + text, steps = 20, seed = 3)
        brain.save(file)
        return brain
    }

    @Test
    fun `a missing file is absent, and a truncated one is damage`() {
        val dir = createTempDirectory("brain-load").toFile()
        val missing = File(dir, "brain.txt")
        assertEquals(CharBrain.Read.Absent, CharBrain.read(missing))
        assertNull(CharBrain.load(missing))

        val file = File(dir, "brain.txt")
        saved(file)
        val lines = file.readLines()
        file.writeText(lines.dropLast(1).joinToString("\n"))

        val read = CharBrain.read(file)
        assertTrue("a truncated brain must not read as a model: $read", read is CharBrain.Read.Corrupt)
        val reason = (read as CharBrain.Read.Corrupt).reason
        assertTrue("the reason must name the missing weight lines: $reason", reason.contains("weights"))
        assertThrows("load() must not turn damage into absence", IOException::class.java) {
            CharBrain.load(file)
        }
    }

    @Test
    fun `a brain with an extra line is refused instead of read partially`() {
        val dir = createTempDirectory("brain-load-extra").toFile()
        val file = File(dir, "brain.txt")
        saved(file)
        file.appendText("0.5\n")

        val read = CharBrain.read(file)
        assertTrue("an oversized brain must not load: $read", read is CharBrain.Read.Corrupt)
        assertTrue(
            "the reason must name the line count: $read",
            (read as CharBrain.Read.Corrupt).reason.contains("found"),
        )
    }
}
