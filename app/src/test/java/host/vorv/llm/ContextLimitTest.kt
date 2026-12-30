package host.vorv.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The provider's OWN words about the window it accepts.
 *
 * The field failure: "The model cannot fit this request on iteration 1: the
 * prompt budget was 100000 tokens with 27 tools rendered" — the app had a
 * number of its own and never heard the provider's. vLLM (the engine NVIDIA
 * serves) names the window and the size of the request it refused:
 *
 *   "This model's maximum context length is 262144 tokens. However, you
 *    requested 300000 tokens (40000 in the messages, 260000 in the
 *    completion). Please reduce the length of the messages."
 *
 * Sources read 2026-12-30:
 *  - https://raw.githubusercontent.com/vllm-project/vllm/v0.9.2/vllm/entrypoints/openai/serving_engine.py
 *  - https://raw.githubusercontent.com/vllm-project/vllm/v0.11.0/vllm/entrypoints/openai/serving_engine.py
 *  - https://docs.api.nvidia.com/nim/reference/nvidia-nemotron-3-ultra-550b-a55b
 */
class ContextLimitTest {

    @Test
    fun `the vllm refusal is read for its window and its size`() {
        val body = "This model's maximum context length is 262144 tokens. However, you requested " +
            "300000 tokens (40000 in the messages, 260000 in the completion). " +
            "Please reduce the length of the messages."

        val limit = ContextLimit.parse(body)

        assertEquals(262_144, limit!!.maxContextTokens)
        assertEquals(300_000, limit.requestedTokens)
    }

    @Test
    fun `the newer vllm wording is read too`() {
        val body = "'max_tokens' or 'max_completion_tokens' is too large: 260000. " +
            "This model's maximum context length is 262144 tokens and your request has " +
            "40000 input tokens (260000 > 262144 - 40000)."

        val limit = ContextLimit.parse(body)

        assertEquals(262_144, limit!!.maxContextTokens)
        // The newer wording says "your request has 40000 input tokens", not
        // "you requested N tokens", so the requested size is left unnamed
        // rather than guessed.
        assertNull(limit.requestedTokens)
    }

    @Test
    fun `a body that names no window gives no window`() {
        assertNull(ContextLimit.parse("""{"error":{"message":"invalid api key"}}"""))
        assertNull(ContextLimit.parse(""))
        assertNull(ContextLimit.parse(null))
    }

    @Test
    fun `the room left for messages counts the tools the reply and a margin`() {
        val limit = ContextLimit(maxContextTokens = 100_000)

        val room = limit.roomForMessages(toolTokens = 30_000, outputTokens = 8_192)

        // 100000 - 30000 - 8192 - 1024 of margin.
        assertEquals(60_784, room)
    }

    @Test
    fun `a window with thousand separators is read`() {
        val limit = ContextLimit.parse("This model's maximum context length is 1,048,576 tokens.")

        assertEquals(1_048_576, limit!!.maxContextTokens)
        assertTrue(limit.maxContextTokens > 0)
    }
}
