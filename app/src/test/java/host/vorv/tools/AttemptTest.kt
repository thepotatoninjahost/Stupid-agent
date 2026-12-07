package host.vorv.tools

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AttemptTest {

    private val lines = mutableListOf<String>()
    private val original = Attempt.logger

    @Before
    fun capture() {
        lines.clear()
        Attempt.logger = { lines += it }
    }

    @After
    fun restore() {
        Attempt.logger = original
    }

    // A-193: Attempt promises it never throws, even if the logger a caller
    // installed throws while reporting the original failure.
    @Test
    fun `a throwing logger cannot mask the original failure`() {
        Attempt.logger = { throw IllegalStateException("logger broke") }
        assertNull(Attempt.of("read a file") { error("the real failure") })
    }

    @Test
    fun `a success returns the value and says nothing`() {
        assertEquals("ok", Attempt.of("read a file") { "ok" })
        assertTrue("a success must not be logged as a failure", lines.isEmpty())
    }

    @Test
    fun `a failure returns null and names what failed and why`() {
        assertNull(Attempt.of("read a file") { error("no such file") })

        assertEquals(1, lines.size)
        assertTrue(lines.single(), lines.single().contains("read a file"))
        assertTrue(lines.single(), lines.single().contains("IllegalStateException"))
        assertTrue(lines.single(), lines.single().contains("no such file"))
    }

    // A-72: a stopped task must unwind, not carry on with null, and an
    // OutOfMemoryError must not be mistaken for a survivable failure.
    @Test
    fun `cancellation propagates and is not logged as a failure`() {
        assertThrows(kotlinx.coroutines.CancellationException::class.java) {
            Attempt.of("optional context") { throw kotlinx.coroutines.CancellationException("stopped") }
        }
        assertTrue("a cancellation is not an audit failure", lines.isEmpty())
    }

    @Test
    fun `fatal errors are not swallowed`() {
        assertThrows(OutOfMemoryError::class.java) {
            Attempt.of("load a model") { throw OutOfMemoryError("no memory") }
        }
    }

    @Test
    fun `orDefault gives the fallback and still logs`() {
        assertEquals(7, Attempt.orDefault("count the files", 7) { error("boom") })
        assertEquals(1, lines.size)
    }
}
