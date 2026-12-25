package host.vorv.tools

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * After an install or update Android drops and rebinds accessibility for a moment.
 * The phone test must wait for that reconnect, not report "testing was switched off".
 */
class NativeTestServiceWaitTest {

    @Test
    fun waitsForServiceThatComesBackAfterPackageChange() = runBlocking {
        var attempts = 0
        val found = waitForService(timeoutMs = 1_000L, pauseMs = 10L) {
            attempts++
            if (attempts >= 4) "service" else null
        }
        assertEquals("service", found)
        assertEquals("must keep checking until the service is bound again", 4, attempts)
    }

    @Test
    fun givesUpWhenServiceStaysOff() = runBlocking {
        var attempts = 0
        val found = waitForService(timeoutMs = 40L, pauseMs = 10L) {
            attempts++
            null
        }
        assertNull(found)
        assertTrue("must have retried before giving up", attempts > 1)
    }

    @Test
    fun reconnectWindowCoversTheRebindPause() {
        assertTrue(SERVICE_RECONNECT_MS >= 3_000L)
    }
}
