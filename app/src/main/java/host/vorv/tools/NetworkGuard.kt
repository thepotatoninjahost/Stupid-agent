package host.vorv.tools

import okhttp3.Dns
import java.net.Inet6Address
import java.net.InetAddress
import java.net.UnknownHostException

/**
 * Egress guard for every network-capable tool (audit: SSRF/local-network
 * hardening). web_fetch resolves through [PublicDns] — an OkHttp Dns that
 * refuses loopback, link-local, site-local, unique-local and any-local
 * addresses — and browser_automate pre-checks the host with [checkHostAllowed]
 * before any WebView load. Together this stops the LLM from aiming the agent
 * at localhost services, router admin panels, or cloud metadata endpoints.
 */
object NetworkGuard {

    /** Hostnames never allowed, regardless of what they resolve to. */
    private val BLOCKED_HOSTS = setOf(
        "localhost",
        "ip6-localhost",
        "ip6-loopback",
        "metadata.google.internal",
        "metadata.goog",
    )

    /** Hostname suffixes never allowed. */
    private val BLOCKED_SUFFIXES = listOf(".localhost", ".local", ".internal")

    fun isBlockedHost(host: String): Boolean {
        val h = host.trim().lowercase().trimEnd('.')
        if (h.isEmpty()) return true
        if (h in BLOCKED_HOSTS) return true
        if (BLOCKED_SUFFIXES.any { h.endsWith(it) }) return true
        // Bare IP literal — let isBlockedAddress judge it.
        return false
    }

    fun isBlockedAddress(addr: InetAddress): Boolean {
        if (addr.isAnyLocalAddress) return true
        if (addr.isLoopbackAddress) return true
        if (addr.isLinkLocalAddress) return true
        if (addr.isSiteLocalAddress) return true
        if (addr.isMulticastAddress) return true
        if (addr is Inet6Address) {
            // #72: an IPv4-mapped/compatible address (::ffff:127.0.0.1) carries
            // none of the IPv4 flags — the 0xff bytes at 10-11 defeat the ::1
            // test, and the CGNAT branch below only reads 4-byte addresses —
            // so judge the embedded IPv4 address instead of the wrapper.
            embeddedIPv4(addr)?.let { if (isBlockedAddress(it)) return true }
            // IPv6 unique-local fc00::/7 (siteLocal only covers deprecated fec0::/10).
            val first = addr.getAddress()[0].toInt() and 0xFF
            if (first and 0xFE == 0xFC) return true
        }
        // Carrier-grade NAT 100.64.0.0/10 (audit L-4): first octet 100,
        // second octet 64..127 — the ISP-shared address space mobile
        // carriers use internally; same class of "not the public internet"
        // as RFC1918.
        val bytes = addr.address
        if (bytes.size == 4) {
            val o1 = bytes[0].toInt() and 0xFF
            val o2 = bytes[1].toInt() and 0xFF
            if (o1 == 100 && o2 in 64..127) return true
        }
        return false
    }

    /**
     * The IPv4 address embedded in ::ffff:a.b.c.d (mapped) or the deprecated
     * ::a.b.c.d (compatible), or null for any other IPv6 address. Four bytes
     * is always a legal length, so the address cannot fail to build here.
     */
    private fun embeddedIPv4(addr: Inet6Address): InetAddress? {
        val b = addr.address
        if (b.size != 16) return null
        val mapped = (0..9).all { b[it] == 0.toByte() } &&
            b[10] == 0xFF.toByte() && b[11] == 0xFF.toByte()
        val compatible = (0..11).all { b[it] == 0.toByte() }
        if (!mapped && !compatible) return null
        return InetAddress.getByAddress(b.copyOfRange(12, 16))
    }

    /**
     * Resolves [host] and throws [UnknownHostException] when the host or ANY
     * resolved address is private/loopback. Used by browser_automate before
     * loadUrl (WebView has no DNS hook, so this is the check point).
     */
    @Throws(UnknownHostException::class)
    fun checkHostAllowed(host: String) {
        resolveChecked(host)
    }

    /**
     * H-2 (code review, 2026-11): the guest egress proxy needs the ADDRESSES it
     * vetted, not just a yes/no — resolving a second time to connect would
     * reopen the DNS-rebinding hole [PublicDns] exists to close. This is the one
     * resolution path: denylist, then DNS, then reject if ANY address is
     * private/loopback.
     */
    @Throws(UnknownHostException::class)
    fun resolveChecked(host: String): List<InetAddress> {
        if (isBlockedHost(host)) {
            throw UnknownHostException("Vorv network guard: host '$host' is not allowed")
        }
        // IP literal?
        val literal = parseLiteral(host)
        if (literal != null) {
            if (isBlockedAddress(literal)) {
                throw UnknownHostException("Vorv network guard: address '$host' is private/loopback")
            }
            return listOf(literal)
        }
        val addrs = Dns.SYSTEM.lookup(host)
        val bad = addrs.firstOrNull { isBlockedAddress(it) }
        if (bad != null) {
            throw UnknownHostException(
                "Vorv network guard: '$host' resolves to a private/loopback address (${bad.hostAddress})"
            )
        }
        if (addrs.isEmpty()) {
            throw UnknownHostException("Vorv network guard: '$host' resolved to no address")
        }
        return addrs
    }


    /**
     * Syntactic IP-literal detection (audit L-8): a hostname that IS an
     * IPv4/IPv6 literal is parsed without any DNS lookup — InetAddress
     * .getByName performs a lookup for non-literals despite the old
     * comment claiming otherwise.
     */
    private val ipv4Literal = Regex(
        "^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$")

    private fun parseLiteral(host: String): InetAddress? {
        val h = host.trim().removePrefix("[").removeSuffix("]")
        // IPv4 literal — validate octets syntactically, then build.
        ipv4Literal.find(h)?.let { m ->
            val octets = m.destructured.toList().map { it.toInt() }
            if (octets.all { it in 0..255 }) {
                return runCatching { InetAddress.getByAddress(
                    octets.map { it.toByte() }.toByteArray()) }.getOrNull()
            }
            return null
        }
        // IPv6 literal — contains a colon and only hex/colon/dot/percent chars.
        if (h.contains(':') &&
            h.all { it.isDigit() || it == ':' || it == '.' || it == '%' ||
                (it.lowercaseChar() in 'a'..'f') }
        ) {
            return runCatching { InetAddress.getByName(h) }.getOrNull() // literal: no DNS
        }
        return null // a real hostname — resolution path decides
    }

    /**
     * OkHttp Dns implementation: system resolution, then reject if ANY
     * returned address is private/loopback. Wiring this into an OkHttpClient
     * makes SSRF-to-LAN impossible for every request through that client.
     */
    object PublicDns : Dns {
        override fun lookup(hostname: String): List<InetAddress> = resolveChecked(hostname)
    }
}
