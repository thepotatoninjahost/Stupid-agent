package host.vorv.appbuild

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A fallback must never be silent. The card's line names the model that
 * answered, the one that was tried first, and every refusal in between — and a
 * refused 8192-token reply reads as a cap refusal, not as a missing model.
 */
class AppBuildModelFallbackTest {

    @Test
    fun `the fallback line names the refusal and the model that answered`() {
        val line = AppBuildModel.fallbackNote(
            used = "nvidia/nemotron-3.5-bolt-e4b",
            fellBackFrom = AppBuildModel.PRIMARY,
            refusals = listOf(
                "${AppBuildModel.PRIMARY} refused the 8192-token reply: max_tokens must be <= 4096",
            ),
        )

        assertTrue("the answering model must be named: $line", line.contains("nemotron-3.5-bolt-e4b"))
        assertTrue(
            "the first model must be named as the one that was refused: $line",
            line.contains("fell back from ${AppBuildModel.PRIMARY}"),
        )
        assertTrue("the refused cap must be named as 8192: $line", line.contains("8192"))
        assertTrue("the endpoint's own words must survive: $line", line.contains("max_tokens must be <= 4096"))
    }

    @Test
    fun `a model id refusal is not reported as a cap refusal`() {
        val line = AppBuildModel.fallbackNote(
            used = "nvidia/nemotron-3.5-bolt-e4b",
            fellBackFrom = AppBuildModel.PRIMARY,
            refusals = listOf("${AppBuildModel.PRIMARY} is not in the provider's list"),
        )

        assertTrue(line.contains("is not in the provider's list"))
        assertTrue("no cap was refused, so 8192 must not appear: $line", !line.contains("8192"))
    }
}
