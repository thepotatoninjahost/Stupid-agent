package host.vorv

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * #240: `send()` read the saved model straight from preferences, so a removed
 * id was resolved and requested again on every task. The saved value is now
 * normalized before it reaches the route builder, and `usableSavedModel` is
 * that one rule.
 */
class RemovedModelSavedTest {

    @Test
    fun `a removed id becomes blank`() {
        assertEquals("", usableSavedModel("openai/gpt-oss-20b"))
        assertEquals("", usableSavedModel("z-ai/glm-4.6"))
        assertEquals("", usableSavedModel("  openai/gpt-oss-20b  "))
    }

    @Test
    fun `a live id is kept exactly`() {
        assertEquals("qwen/qwen3-coder", usableSavedModel("qwen/qwen3-coder"))
        assertEquals("", usableSavedModel(""))
    }
}
