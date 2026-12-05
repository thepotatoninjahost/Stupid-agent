package host.vorv.learn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

/** #61: a duplicated merge pair must not load with the later rank. */
class TokenizerDuplicateMergeTest {

    @Test
    fun `a file with a duplicate merge is refused`() {
        val dir = Files.createTempDirectory("tok-dup").toFile()
        val file = java.io.File(dir, "tokenizer.txt")
        val tok = Tokenizer.train("the quick brown fox jumps over the lazy dog\n".repeat(20), 300)
        tok.save(file)

        val lines = file.readLines().toMutableList()
        assertTrue("the trained tokenizer must have at least one merge", lines.size > 2)
        lines.add(lines[2])
        file.writeText(lines.joinToString("\n") + "\n")

        val error = runCatching { Tokenizer.load(file) }.exceptionOrNull()
        assertTrue(
            "a duplicate pair would make the rank depend on file order: $error",
            error is IllegalArgumentException,
        )
        dir.deleteRecursively()
    }

    @Test
    fun `saving over an existing tokenizer keeps a readable file`() {
        val dir = Files.createTempDirectory("tok-save").toFile()
        val file = java.io.File(dir, "tokenizer.txt")
        Tokenizer.train("first corpus text\n".repeat(20), 300).save(file)
        val second = Tokenizer.train("second corpus text, different words\n".repeat(20), 300)
        second.save(file)
        val loaded = Tokenizer.load(file)
        assertEquals(second.vocabSize, loaded.vocabSize)
        dir.deleteRecursively()
    }
}
