package host.vorv.llm.provider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A bad model id at a working door is a fact about the MODEL, not the door.
 * The owner's rule: move on and keep working, and do not retry a dead id. These
 * pin that a model refusal rests only that model, for the right time, and that
 * the door's other models stay available.
 */
class ProviderRouterModelRestTest {

    private val nvidiaDaily = ProviderPool.restMinutes("nvidia", daily = true) * 60_000L
    private val nvidiaRate = ProviderPool.restMinutes("nvidia", daily = false) * 60_000L

    @Test
    fun `a model refusal rests only that model, never the whole door`() {
        var now = 1_000L
        val router = ProviderRouter(clock = { now })

        router.recordModel("nvidia", "nvidia/model-that-is-gone", 404, "no such model")

        assertTrue("the dead model is rested", router.isModelResting("nvidia", "nvidia/model-that-is-gone"))
        assertFalse("the door itself is not rested", router.isResting("nvidia"))
        assertFalse("the door is not cooling", router.cooling("nvidia"))
        assertFalse(
            "the door's other models are fine",
            router.isModelResting("nvidia", "nvidia/model-that-answers"),
        )
        assertEquals(
            "a 404 is a structural fault: rest for the door's daily time",
            1_000L + nvidiaDaily,
            router.modelRestingUntil("nvidia", "nvidia/model-that-is-gone"),
        )
    }

    @Test
    fun `a rate limit rests the model for the short time, not a day`() {
        var now = 5_000L
        val router = ProviderRouter(clock = { now })

        router.recordModel("nvidia", "nvidia/busy-model", 429, "too many requests")

        assertEquals(
            "a burst is a short rest",
            5_000L + nvidiaRate,
            router.modelRestingUntil("nvidia", "nvidia/busy-model"),
        )
        assertTrue("still resting right now", router.isModelResting("nvidia", "nvidia/busy-model"))
    }

    @Test
    fun `a model that answers later clears its rest`() {
        var now = 1_000L
        val router = ProviderRouter(clock = { now })

        router.recordModel("nvidia", "nvidia/model", 404, "gone")
        assertTrue(router.isModelResting("nvidia", "nvidia/model"))

        now += nvidiaDaily + 1
        assertFalse("the rest has ended", router.isModelResting("nvidia", "nvidia/model"))

        router.recordModel("nvidia", "nvidia/model", 200)
        assertNull("a success clears the rest at once", router.modelRestingUntil("nvidia", "nvidia/model"))
    }

    @Test
    fun `forgetting a door forgets its model rests too`() {
        val router = ProviderRouter(clock = { 1_000L })
        router.recordModel("nvidia", "nvidia/dead", 404)
        assertTrue(router.isModelResting("nvidia", "nvidia/dead"))

        router.forget("nvidia")

        assertFalse("forget clears the model's rest", router.isModelResting("nvidia", "nvidia/dead"))
    }

    @Test
    fun `clear wipes every model rest`() {
        val router = ProviderRouter(clock = { 1_000L })
        router.recordModel("nvidia", "a", 404)
        router.recordModel("groq", "b", 410)

        router.clear()

        assertFalse(router.isModelResting("nvidia", "a"))
        assertFalse(router.isModelResting("groq", "b"))
    }

    @Test
    fun `model rests are independent per door`() {
        val router = ProviderRouter(clock = { 1_000L })
        router.recordModel("nvidia", "qwen/qwen3-coder", 404)

        assertTrue(router.isModelResting("nvidia", "qwen/qwen3-coder"))
        assertFalse(
            "the same id at another door is a different fact",
            router.isModelResting("groq", "qwen/qwen3-coder"),
        )
    }
}
