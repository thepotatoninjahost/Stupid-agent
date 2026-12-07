package host.vorv.llm.provider

/**
 * H-5 (code review, 2026-11): a provider address is where the prompt and the
 * key are sent, so it must be TLS unless it is a loopback test server. A
 * cleartext address typed into Setup used to be accepted and used.
 */
object ProviderUrl {

    /** Null when the address is acceptable, otherwise the sentence to show. */
    fun rejectionReason(baseUrl: String): String? {
        val base = baseUrl.trim()
        if (base.isEmpty()) return null // Step 22 resolves blank to the owner's default
        if (base.startsWith("https://", ignoreCase = true)) return null
        // A-177: loopback cleartext used to be allowed "for a test server",
        // but Android's cleartext policy and NetworkGuard both refuse it, so
        // the address was accepted here and then failed inside retries with a
        // generic error. Refuse it once, with the real reason.
        if (isLoopbackTest(base)) {
            return if (cleartextLoopbackAllowed()) null else
                "loopback addresses are not usable as a provider on Android: cleartext HTTP is " +
                    "blocked, and Vorv's network guard refuses localhost and 127.0.0.1. Use an https:// address."
        }
        return "the provider address must start with https:// (got $base)"
    }

    /**
     * A-177: ask Android's own policy rather than assuming. On the phone the
     * policy refuses cleartext, so the loopback allowance stops here with a
     * real reason; on a plain JVM (unit tests, tools) there is no Android
     * policy and a MockWebServer may use http://localhost.
     */
    private fun cleartextLoopbackAllowed(): Boolean {
        // A plain JVM (unit tests, command-line tools) has no Android network
        // policy; Android's VM is Dalvik/ART, where the policy is the truth.
        val vm = System.getProperty("java.vm.name").orEmpty()
        if (!vm.contains("Dalvik", ignoreCase = true)) return true
        return try {
            android.security.NetworkSecurityPolicy.getInstance()
                .isCleartextTrafficPermitted("localhost")
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * `http://127.0.0.1:8080` and `http://localhost:8080` are recognised so the
     * policy above can answer; the host must be exactly that, not a name that
     * merely starts with it.
     */
    private fun isLoopbackTest(base: String): Boolean {
        val lower = base.lowercase()
        if (!lower.startsWith("http://")) return false
        val authority = lower.removePrefix("http://").substringBefore('/').substringBefore('?')
        val host = authority.substringBefore(':')
        return host == "127.0.0.1" || host == "localhost"
    }
}
