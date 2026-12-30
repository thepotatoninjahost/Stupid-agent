package host.vorv.kernel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 0.9.91: the breaker that catches a model going round in circles.
 *
 * The old breaker only compared a call with the one before it. A model that
 * alternated `file_read(A) → file_read(B) → file_read(A) → …` never repeated
 * the same call twice IN A ROW, so it was never caught: it ran until the
 * iteration cap, doing nothing.
 */
class RepeatBreakerCycleTest {

    private fun judge(
        breaker: RepeatBreaker,
        name: String,
        args: String,
        iteration: Int,
    ) = breaker.judge(name, args, iteration)

    /**
     * The alternating model is caught.
     */
    @Test
    fun `an alternating model is caught as cycling`() {
        val breaker = RepeatBreaker()
        val verdicts = (1..8).map { i ->
            val args = if (i % 2 == 1) "A" else "B"
            judge(breaker, "file_read", args, i)
        }

        assertTrue(
            "the cycle must be seen: $verdicts",
            verdicts.any { it is RepeatBreaker.Verdict.Correct || it is RepeatBreaker.Verdict.Stop },
        )
    }

    /**
     * The cycle is corrected ONCE, and then the model that keeps cycling is
     * stopped. One correction is the whole point: the model gets a chance to
 * change its mind before the task ends.
     */
    @Test
    fun `a model that keeps cycling is corrected once and then stopped`() {
        val breaker = RepeatBreaker()
        var corrections = 0
        var stops = 0
        (1..30).forEach { i ->
            val args = if (i % 2 == 1) "A" else "B"
            when (judge(breaker, "file_read", args, i)) {
                is RepeatBreaker.Verdict.Correct -> corrections++
                is RepeatBreaker.Verdict.Stop -> stops++
                else -> Unit
            }
        }

        assertEquals("the model gets exactly one correction", 1, corrections)
        assertTrue("the cycle must end the task", stops >= 1)
    }

    /**
     * The stop message says the model was going in circles, not that it
     * repeated one call — the owner is told what actually happened.
     */
    @Test
    fun `the stop message names the circle`() {
        val breaker = RepeatBreaker()
        (1..30).forEach { i ->
            val args = if (i % 2 == 1) "A" else "B"
            judge(breaker, "file_read", args, i)
        }
        val message = breaker.stopMessage("file_read", cycling = true)

        assertTrue("the message must name the circle: $message", message.contains("circles"))
        assertTrue("the message must ask the owner: $message", message.contains("Do you want me to continue"))
    }

    /**
     * A model that is NOT cycling is left alone: the ordinary identical-call
     * rule still applies, and nothing else.
     */
    @Test
    fun `a model that changes its work every time is not called a cycle`() {
        val breaker = RepeatBreaker()
        val verdicts = (1..8).map { judge(breaker, "file_read", "file-$it", it) }

        assertTrue(
            "real work must not be called a cycle: $verdicts",
            verdicts.none { it is RepeatBreaker.Verdict.Correct || it is RepeatBreaker.Verdict.Stop },
        )
    }

    /**
     * The identical-call rule still works exactly as before: the same call
     * five times in a row is corrected, and a sixth one later stops the task.
     */
    @Test
    fun `the identical call rule still works`() {
        val breaker = RepeatBreaker()
        val first = (1..5).map { judge(breaker, "file_read", "same", it) }
        assertTrue(
            "the fifth identical call must be corrected: $first",
            first.last() is RepeatBreaker.Verdict.Correct,
        )
        val later = judge(breaker, "file_read", "same", 6)
        assertTrue("the sixth must stop the task", later is RepeatBreaker.Verdict.Stop)
    }
}
