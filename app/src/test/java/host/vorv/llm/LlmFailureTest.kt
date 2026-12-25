package host.vorv.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The owner sees these sentences, so each one must name a next step. */
class LlmFailureTest {

    // A-171: ProviderChainLlm switches on these predicates; no test built an
    // exception to assert them, and the body-only entitlement strings were
    // never exercised.
    @Test
    fun `the failure predicates match what the provider sends`() {
        val entitled = listOf(
            LlmHttpException(402, ""),
            LlmHttpException(400, "insufficient balance"),
            LlmHttpException(400, "no quota left"),
            LlmHttpException(400, "quota exceeded"),
            LlmHttpException(400, "account in arrears"),
            LlmHttpException(400, "billing problem"),
        )
        entitled.forEach { assertTrue("should be notEntitled: ${it.message}", it.notEntitled) }

        assertTrue(LlmHttpException(404, "").unknownModel)
        assertTrue(LlmHttpException(400, "model not found").unknownModel)
        assertTrue("a 400 without model is not unknown", !LlmHttpException(400, "bad request").unknownModel)

        assertTrue(LlmHttpException(429, "").overloaded)
        assertTrue(LlmHttpException(503, "").overloaded)
        assertTrue(!LlmHttpException(401, "").overloaded)
    }

    @Test
    fun `a refused key points at the key`() {
        val s = explainLlmFailure(LlmHttpException(401, "unauthorized"))
        assertTrue(s, s.contains("refused the key"))
    }

    @Test
    fun `a wrong model name points at Refresh list`() {
        assertTrue(explainLlmFailure(LlmHttpException(404, "not found")).contains("Refresh list"))
        assertTrue(explainLlmFailure(LlmHttpException(400, "model not found")).contains("Refresh list"))
    }

    @Test
    fun `no credit says pick a free model`() {
        assertTrue(explainLlmFailure(LlmHttpException(402, "insufficient balance")).contains("Pick a free model"))
    }

    @Test
    fun `rate limiting says it is not the key`() {
        assertTrue(explainLlmFailure(LlmHttpException(429, "slow down")).contains("not your key"))
    }

    /**
     * #90: the 429 sentence hardcoded OpenRouter's free-tier numbers, so the
     * owner of a key from any other provider was told a quota that does not apply.
     * The on-device model was removed on 2026-12-25, so the sentence must offer
     * a cloud next step, never a local model that no longer exists.
     */
    @Test
    fun `rate limiting names no other provider's quota and offers a cloud next step`() {
        val s = explainLlmFailure(LlmHttpException(429, "slow down"))
        assertTrue(s, !s.contains("OpenRouter"))
        assertTrue(s, !s.contains("20 requests"))
        assertTrue(s, !s.contains("50 a day"))
        assertTrue(s, !s.contains("local model"))
        assertTrue(s, s.contains("another free provider"))
    }

    @Test
    fun `an outage is not blamed on the owner`() {
        assertTrue(explainLlmFailure(LlmHttpException(503, "maintenance")).contains("Not your configuration"))
    }

    @Test
    fun `a plain exception keeps its own message`() {
        assertEquals("disk full", explainLlmFailure(IllegalStateException("disk full")))
        assertEquals("IllegalStateException", explainLlmFailure(IllegalStateException()))
    }
}
