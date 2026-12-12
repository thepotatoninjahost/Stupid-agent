package host.vorv.tools

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Inet6Address
import java.net.InetAddress

class NetworkGuardTest {

    // ---------------------------------------------------- hostnames

    @Test fun `localhost blocked`() {
        assertTrue(NetworkGuard.isBlockedHost("localhost"))
        assertTrue(NetworkGuard.isBlockedHost("LOCALHOST"))
        assertTrue(NetworkGuard.isBlockedHost("localhost."))
    }

    @Test fun `local suffixes blocked`() {
        assertTrue(NetworkGuard.isBlockedHost("printer.local"))
        assertTrue(NetworkGuard.isBlockedHost("api.internal"))
        assertTrue(NetworkGuard.isBlockedHost("x.localhost"))
    }

    @Test fun `metadata endpoints blocked`() {
        assertTrue(NetworkGuard.isBlockedHost("metadata.google.internal"))
        assertTrue(NetworkGuard.isBlockedHost("metadata.goog"))
    }

    @Test fun `public hosts allowed`() {
        assertFalse(NetworkGuard.isBlockedHost("example.com"))
        assertFalse(NetworkGuard.isBlockedHost("api.example.com"))
        assertFalse(NetworkGuard.isBlockedHost("github.com"))
    }

    // ---------------------------------------------------- addresses (IP literals — no DNS)

    @Test fun `loopback blocked`() {
        assertTrue(NetworkGuard.isBlockedAddress(InetAddress.getByName("127.0.0.1")))
        assertTrue(NetworkGuard.isBlockedAddress(InetAddress.getByName("::1")))
    }

    @Test fun `private v4 ranges blocked`() {
        assertTrue(NetworkGuard.isBlockedAddress(InetAddress.getByName("10.0.0.1")))
        assertTrue(NetworkGuard.isBlockedAddress(InetAddress.getByName("192.168.1.1")))
        assertTrue(NetworkGuard.isBlockedAddress(InetAddress.getByName("172.16.0.1")))
        assertTrue(NetworkGuard.isBlockedAddress(InetAddress.getByName("172.31.255.255")))
    }

    @Test fun `link local blocked`() {
        assertTrue(NetworkGuard.isBlockedAddress(InetAddress.getByName("169.254.169.254")))
        assertTrue(NetworkGuard.isBlockedAddress(InetAddress.getByName("fe80::1")))
    }

    @Test fun `ipv6 unique local blocked`() {
        assertTrue(NetworkGuard.isBlockedAddress(InetAddress.getByName("fd00::1")))
        assertTrue(NetworkGuard.isBlockedAddress(InetAddress.getByName("fc00::1")))
    }

    /**
     * A-200: the L-4 carrier-grade NAT rule and the multicast rejection had
     * no case, so deleting either branch would leave the suite green.
     */
    @Test fun `carrier-grade NAT is blocked, its neighbours are not`() {
        assertTrue(NetworkGuard.isBlockedAddress(InetAddress.getByName("100.64.0.1")))
        assertTrue(NetworkGuard.isBlockedAddress(InetAddress.getByName("100.127.255.255")))
        assertFalse(NetworkGuard.isBlockedAddress(InetAddress.getByName("100.63.255.255")))
        assertFalse(NetworkGuard.isBlockedAddress(InetAddress.getByName("100.128.0.0")))
    }

    @Test fun `multicast addresses are blocked`() {
        assertTrue(NetworkGuard.isBlockedAddress(InetAddress.getByName("224.0.0.1")))
    }

    @Test fun `public addresses allowed`() {
        assertFalse(NetworkGuard.isBlockedAddress(InetAddress.getByName("8.8.8.8")))
        assertFalse(NetworkGuard.isBlockedAddress(InetAddress.getByName("1.1.1.1")))
        assertFalse(NetworkGuard.isBlockedAddress(InetAddress.getByName("2606:4700:4700::1111")))
    }

    // ---------------------------------------------------- checkHostAllowed

    @Test fun `checkHostAllowed throws for localhost`() {
        val ex = runCatching { NetworkGuard.checkHostAllowed("localhost") }.exceptionOrNull()
        assertTrue(ex is java.net.UnknownHostException)
    }

    @Test fun `checkHostAllowed throws for private ip literal`() {
        val ex = runCatching { NetworkGuard.checkHostAllowed("192.168.1.1") }.exceptionOrNull()
        assertTrue(ex is java.net.UnknownHostException)
    }

    @Test fun `checkHostAllowed throws for any local`() {
        val ex = runCatching { NetworkGuard.checkHostAllowed("0.0.0.0") }.exceptionOrNull()
        assertTrue(ex is java.net.UnknownHostException)
    }

    // ------------------------------------------- IPv4-mapped IPv6 (#72)

    @Test fun `ipv4-mapped ipv6 literals are judged by the embedded ipv4 address`() {
        for (v4 in listOf("127.0.0.1", "10.1.2.3", "192.168.0.1", "169.254.169.254", "100.64.0.1")) {
            assertTrue(v4, NetworkGuard.isBlockedAddress(mappedIn6(v4)))
        }
        assertFalse(
            "a public address inside a mapped literal stays allowed",
            NetworkGuard.isBlockedAddress(mappedIn6("8.8.8.8")),
        )
        // The deprecated ::a.b.c.d (compatible) form is the same defect.
        assertTrue(NetworkGuard.isBlockedAddress(compatibleIn6("10.1.2.3")))
    }

    /** Built from bytes so the JVM cannot collapse ::ffff:a.b.c.d to Inet4Address. */
    private fun mappedIn6(v4: String): InetAddress {
        val b = ByteArray(16)
        b[10] = 0xFF.toByte()
        b[11] = 0xFF.toByte()
        InetAddress.getByName(v4).address.copyInto(b, 12)
        return Inet6Address.getByAddress(null, b, 0)
    }

    private fun compatibleIn6(v4: String): InetAddress {
        val b = ByteArray(16)
        InetAddress.getByName(v4).address.copyInto(b, 12)
        return Inet6Address.getByAddress(null, b, 0)
    }
}
