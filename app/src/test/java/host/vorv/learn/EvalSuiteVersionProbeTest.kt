package host.vorv.learn

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Old review finding 64 residual: the `knows-suite` probe accepted version "1"
 * or the word "eval" even though EvalSuite.VERSION is 2.
 */
class EvalSuiteVersionProbeTest {

    private val probe = EvalSuite.ALL.first { it.id == "knows-suite" }

    @Test
    fun `the current suite version passes`() {
        assertTrue(EvalSuite.judge(probe, "The evaluation suite version is ${EvalSuite.VERSION}.").passed)
    }

    @Test
    fun `the wrong suite version or the word eval alone does not pass`() {
        assertFalse(
            "version 1 must not pass when the suite is version ${EvalSuite.VERSION}",
            EvalSuite.judge(probe, "It is version 1 of the evaluation suite.").passed,
        )
        assertFalse(
            "the word eval alone must not pass",
            EvalSuite.judge(probe, "The eval suite judges it.").passed,
        )
    }
}
