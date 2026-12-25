package host.vorv.llm.provider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The bug this pins (0.9.18): the owner picks one provider, leaves the model
 * box empty, and the request still goes to another provider's address with
 * its model id — a 401/404 that looks like a bad key.
 *
 * 0.9.30: there is no chain and no hidden fallback model any more. A blank
 * address means the owner's default; an address with no model is refused.
 */
class BrainTargetTest {

    @Test
    fun `a blank address is the owner's default route`() {
        val t = BrainTarget.resolve("", "")
        assertEquals(BrainTarget.DEFAULT_BASE, t.baseUrl)
        assertEquals(BrainTarget.DEFAULT_MODEL, t.modelId)
        assertEquals("nvidia/nemotron-3-ultra-550b-a55b", t.modelId)
        assertNull(BrainTarget.refusal("", ""))
    }

    // A-180: a typed model with a blank address is dropped today. Pin that
    // explicitly (or change it deliberately), and exercise the trims.
    @Test
    fun `a blank address drops a typed model rather than pairing it with the default`() {
        val t = BrainTarget.resolve("", "qwen/qwen3-coder")
        assertEquals(BrainTarget.DEFAULT_BASE, t.baseUrl)
        assertEquals(BrainTarget.DEFAULT_MODEL, t.modelId)
    }

    @Test
    fun `both fields are trimmed before use`() {
        val t = BrainTarget.resolve("  https://x.test/v1  ", "  m  ")
        assertEquals("https://x.test/v1", t.baseUrl)
        assertEquals("m", t.modelId)
    }

    @Test
    fun `a chosen address keeps its model, and trailing slashes are normalised`() {
        val t = BrainTarget.resolve("https://api.example.com/v1/", "some-model")
        assertEquals("https://api.example.com/v1", t.baseUrl)
        assertEquals("some-model", t.modelId)
    }

    @Test
    fun `another provider never receives a model id it was not given`() {
        val t = BrainTarget.resolve("https://openrouter.ai/api/v1", "qwen/qwen3-coder-next")
        assertEquals("https://openrouter.ai/api/v1", t.baseUrl)
        assertEquals("qwen/qwen3-coder-next", t.modelId)
        assertNull(BrainTarget.refusal("https://openrouter.ai/api/v1", "qwen/qwen3-coder-next"))
    }

    @Test
    fun `an address with no model is refused, and says what to do`() {
        assertNotNull(BrainTarget.refusal("https://openrouter.ai/api/v1", ""))
        assertTrue(BrainTarget.refusal("https://openrouter.ai/api/v1", "")!!.contains("Refresh list"))
        // H-5: a cleartext address is refused here too.
        assertNotNull(BrainTarget.refusal("http://openrouter.ai/api/v1", "qwen/qwen3-coder-next"))
    }
    @Test
    fun `the selected provider supplies its own address and default model`() {
        // The 0.9.30 bug this pins: the provider chip named one provider,
        // the key belonged to it, and a blank address silently sent that key
        // to another provider with a model it never chose.
        val t = BrainTarget.resolveFor("", "", ProviderRegistry.DEFAULT_ID)
        assertEquals("https://integrate.api.nvidia.com/v1", t.baseUrl)
        // Free on purpose: the owner never pays for a model.
        assertEquals("nvidia/nemotron-3-ultra-550b-a55b", t.modelId)

        assertEquals(
            "https://router.huggingface.co/v1",
            BrainTarget.baseFor("", "huggingface"),
        )
        assertEquals(
            "https://mine.test/v1",
            BrainTarget.baseFor("https://mine.test/v1", "huggingface"),
        )
        // A provider with no compiled default model must not borrow another
        // vendor's id: the blank stays blank, and refusal says what to do.
        assertEquals("", BrainTarget.modelFor("", "huggingface"))
        assertNotNull(BrainTarget.refusal(BrainTarget.baseFor("", "huggingface"), ""))
    }

    @Test
    fun `the old small NVIDIA default is upgraded to the big free model`() {
        assertEquals(
            "nvidia/nemotron-3-ultra-550b-a55b",
            BrainTarget.modelFor("nvidia/nemotron-3.5-bolt-e4b", "nvidia"),
        )
        assertEquals(
            "nvidia/nemotron-3-ultra-550b-a55b",
            BrainTarget.resolveFor("", "", "nvidia").modelId,
        )
    }
}
