package host.vorv.llm.provider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The window of the models Vorv ships with.
 *
 * The app used to believe one flat 100 000 tokens for every cloud model.
 * That number is wrong in both directions: too small for a 256k model (the
 * conversation is compacted away for nothing) and too big for a 32k model
 * (the request is refused and the task dies on iteration 1).
 *
 * Source read 2026-12-30:
 *  - https://docs.api.nvidia.com/nim/reference/nvidia-nemotron-3-ultra-550b-a55b
 *    "Context Length: Defaults to 256k above. To use up to 1M, set
 *    VLLM_ALLOW_LONG_MAX_MODEL_LEN=1 and --max-model-len 1048576."
 */
class ModelWindowsTest {

    @Test
    fun `the nemotron ultra window is the served default, not the maximum`() {
        assertEquals(262_144, ModelWindows.windowFor("nvidia/nemotron-3-ultra-550b-a55b"))
    }

    @Test
    fun `the small nemotron models are 128k`() {
        assertEquals(131_072, ModelWindows.windowFor("nvidia/nemotron-3.5-lightning-30b-a3b"))
        assertEquals(131_072, ModelWindows.windowFor("nvidia/nemotron-3.5-bolt-e4b"))
        assertEquals(131_072, ModelWindows.windowFor("nvidia/llama-3.3-nemotron-super-49b-v1.5"))
    }

    @Test
    fun `an unknown model is unknown, not guessed`() {
        assertNull(ModelWindows.windowFor("some-other-model"))
        assertNull(ModelWindows.windowFor(""))
    }

    @Test
    fun `the fallback window is deliberately small`() {
        assertEquals(32_768, ModelWindows.UNKNOWN_MODEL_WINDOW)
    }
}
