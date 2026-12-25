package host.vorv.llm.provider

import host.vorv.llm.LlmHttpException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Real-screen fault 0.9.53: Setup said a key worked, then the next chat send
 * failed with "Every free door is resting right now ... until HH:mm" because
 * the passing probe was recorded as `router.record(id, null, "")` — the
 * router's DEAD_ADDRESS path — and rested the working provider for 60 s.
 */
class ProviderProbeRecordTest {

    @Test
    fun `a passing Setup probe records a working door, not a resting one`() {
        val now = 1_000_000L
        val router = ProviderRouter(clock = { now })

        router.recordProbe("nvidia", null)

        assertFalse("a passing probe must not rest the provider", router.cooling("nvidia"))
        assertFalse("a passing probe must not mark the provider dead", router.keyRefused("nvidia"))
        assertEquals(ProviderRouter.Health.OK, router.state("nvidia").health)
        assertEquals(200, router.state("nvidia").code)
        assertEquals(1, router.state("nvidia").wins)
    }

    @Test
    fun `a passing Setup probe clears an earlier rest`() {
        val now = 1_000_000L
        val router = ProviderRouter(clock = { now })
        router.record("nvidia", null, "the address did not answer")
        assertTrue("precondition: the failed probe rested the door", router.cooling("nvidia"))

        router.recordProbe("nvidia", null)

        assertFalse("the later passing probe must clear the rest", router.cooling("nvidia"))
        assertEquals(ProviderRouter.Health.OK, router.state("nvidia").health)
    }

    @Test
    fun `a failing Setup probe still records the real HTTP failure`() {
        val now = 1_000_000L
        val router = ProviderRouter(clock = { now })

        router.recordProbe("nvidia", LlmHttpException(401, "bad key"))

        assertEquals(ProviderRouter.Health.BROKEN_KEY, router.state("nvidia").health)
        assertTrue("a 401 must still be recorded as a refused key", router.keyRefused("nvidia"))
    }

    @Test
    fun `a transport failure in Setup keeps its sentence and rests the door`() {
        val now = 1_000_000L
        val router = ProviderRouter(clock = { now })

        router.recordProbe("nvidia", RuntimeException("unknown host"))

        assertEquals(ProviderRouter.Health.DEAD_ADDRESS, router.state("nvidia").health)
        assertTrue("a dead address must rest", router.cooling("nvidia"))
        assertEquals("unknown host", router.state("nvidia").detail)
    }
}
