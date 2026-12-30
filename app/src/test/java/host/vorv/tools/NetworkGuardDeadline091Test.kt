package host.vorv.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.UnknownHostException

/**
 * 0.9.91: the DNS lookup has a deadline of its own.
 *
 * `Dns.SYSTEM.lookup` blocks for as long as the resolver takes, and a
 * resolver on a broken network can take minutes. Nothing bounded it: the
 * socket timeout does not cover the lookup, and the tool's own wall cannot
 * be reached because the call is still INSIDE the lookup. The owner was
 * told the tool "timed out" — which is not what happened.
 *
 * The lookup now runs on its own thread with a stated deadline.
 */
class NetworkGuardDeadline091Test {

    @Test
    fun `a lookup that answers in time returns its addresses`() {
        val addrs = boundedLookup("example.com", 5_000L) {
            listOf(InetAddress.getByName("93.184.216.34"))
        }
        assertEquals(1, addrs.size)
        assertEquals("93.184.216.34", addrs.first().hostAddress)
    }

    @Test
    fun `a lookup that never answers fails with an honest reason`() {
        val started = System.currentTimeMillis()
        val ex = runCatching {
            boundedLookup("slow.example", 300L) { Thread.sleep(30_000L); emptyList() }
        }.exceptionOrNull()
        val elapsed = System.currentTimeMillis() - started

        assertTrue("the lookup must fail: $ex", ex is UnknownHostException)
        val why = ex!!.message ?: ""
        assertTrue("the reason must name the host: $why", why.contains("slow.example"))
        assertTrue("the reason must say it did not answer in time: $why", why.contains("did not answer within"))
        assertTrue("the deadline must actually cut it short: ${elapsed}ms", elapsed < 10_000L)
    }

    @Test
    fun `a lookup that fails keeps the real cause`() {
        val ex = runCatching {
            boundedLookup("bad.example", 5_000L) { throw UnknownHostException("no such host: bad.example") }
        }.exceptionOrNull()
        assertTrue("the lookup must fail: $ex", ex is UnknownHostException)
        assertTrue(
            "the real reason must survive: ${ex!!.message}",
            ex!!.message!!.contains("no such host"),
        )
    }

    @Test
    fun `a lookup that fails with no reason still says something`() {
        val ex = runCatching {
            boundedLookup("odd.example", 5_000L) { throw IllegalStateException() }
        }.exceptionOrNull()
        assertTrue("the lookup must fail: $ex", ex is UnknownHostException)
        val why = ex!!.message ?: ""
        assertTrue("the reason must not be empty", why.isNotBlank())
        assertTrue("the reason must name the host: $why", why.contains("odd.example"))
    }

    @Test
    fun `a literal address never goes through a lookup`() {
        // The IP-literal path must not touch DNS at all, or a blocked
        // address would be checked only after a lookup that could hang.
        val ex = runCatching { NetworkGuard.checkHostAllowed("127.0.0.1") }.exceptionOrNull()
        assertTrue(ex is UnknownHostException)
    }
}
