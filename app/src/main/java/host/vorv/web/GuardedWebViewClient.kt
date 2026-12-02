package host.vorv.web

import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import okhttp3.OkHttpClient
import java.io.ByteArrayInputStream
import java.util.Collections

/**
 * H-3 (code review, 2026-11): one guarded WebView client for every browser
 * surface. `browser_automate` checked sub-resources; the web harness that runs
 * a project's own app did not, so a page under test could fetch any host.
 *
 * The policy belongs to the caller: [allow] is asked about EVERY request and
 * decides about non-http schemes too. This class only enforces the answer, and
 * proxies allowed requests through [client] (DNS-pinned by the caller) so the
 * connection uses exactly the address the policy vetted.
 *
 * [open] because a WebView holds one client and callers still need their own
 * lifecycle callbacks (`onPageFinished`, `onReceivedError`).
 */
open class GuardedWebViewClient(
    private val allow: (Uri) -> Boolean,
    private val onBlocked: (String) -> Unit,
    private val client: OkHttpClient,
) : WebViewClient() {

    override fun shouldOverrideUrlLoading(
        view: WebView?,
        request: WebResourceRequest?,
    ): Boolean {
        val url = request?.url ?: return false
        if (allow(url)) return false
        onBlocked(url.toString())
        return true
    }

    /**
     * Runs on a WebView IO thread, not the main thread: [onBlocked] must be
     * thread-safe at the call site.
     *
     * A-9: a redirect is a new URL and must pass [allow] like any other.
     * OkHttp follows redirects inside RetryAndFollowUpInterceptor, below this
     * client, so the caller's client is built with redirects disabled and the
     * hops are walked here, each one checked BEFORE its request is made.
     */
    override fun shouldInterceptRequest(
        view: WebView?,
        request: WebResourceRequest?,
    ): WebResourceResponse? {
        val url = request?.url ?: return null
        if (!allow(url)) {
            // A blocked sub-resource (iframe/fetch/XHR): serve an honest 403
            // instead of letting the WebView fetch it. Returning null here
            // would let the request through.
            onBlocked(url.toString())
            return refusal(403, "Blocked", "blocked by Vorv network guard")
        }
        val scheme = url.scheme?.lowercase()
        // A-10: data:, blob: and about: are the page's own resources; the
        // WebView serves them itself and they never touch the network. Only
        // http(s) is proxied, so only http(s) can fail as a proxy error.
        if (scheme != "http" && scheme != "https") return null
        // Proxy through the caller's DNS-pinned client so the connection uses
        // EXACTLY the addresses that were checked.
        return try {
            var req = okhttp3.Request.Builder().url(url.toString()).build()
            var hops = 0
            while (hops <= MAX_REDIRECTS) {
                val resp = client.newCall(req).execute()
                if (!resp.isRedirect) return webResponse(resp)
                val location = resp.header("Location")
                resp.close()
                if (location.isNullOrBlank()) {
                    return refusal(502, "Proxy failed", "redirect without a Location header")
                }
                if (hops == MAX_REDIRECTS) {
                    return refusal(502, "Proxy failed", "too many redirects")
                }
                val next = req.url.resolve(location)
                if (next == null || (next.scheme != "http" && next.scheme != "https")) {
                    onBlocked(next?.toString() ?: location)
                    return refusal(403, "Blocked", "redirect to a non-http(s) URL was blocked")
                }
                if (!allow(Uri.parse(next.toString()))) {
                    onBlocked(next.toString())
                    return refusal(403, "Blocked", "redirect blocked by Vorv network guard")
                }
                req = req.newBuilder().url(next).build()
                hops++
            }
            refusal(502, "Proxy failed", "too many redirects")
        } catch (e: Exception) {
            // A-10: never hand an allowed http(s) request back to the WebView.
            // Returning null makes the WebView fetch it itself with the system
            // resolver - the exact TOCTOU this client exists to close.
            refusal(502, "Proxy failed", "proxy failed; the request was not forwarded")
        }
    }

    /** The WebView-facing form of a proxied response. */
    private fun webResponse(resp: okhttp3.Response): WebResourceResponse {
        val contentType = resp.header("Content-Type") ?: "application/octet-stream"
        val (mime, charset) = contentType.split(";", limit = 2)
            .let { it[0].trim() to it.getOrNull(1)?.trim()?.removePrefix("charset=") }
        val headers = mutableMapOf<String, String>()
        for ((k, v) in resp.headers) headers[k] = v
        val body = resp.body?.byteStream() ?: ByteArrayInputStream(ByteArray(0))
        return WebResourceResponse(mime, charset, resp.code, resp.message, headers, body)
    }

    private fun refusal(status: Int, reason: String, message: String): WebResourceResponse =
        WebResourceResponse(
            "text/plain", "utf-8", status, reason,
            Collections.emptyMap(),
            ByteArrayInputStream(message.toByteArray()),
        )

    private companion object {
        /** A-9: a proxy chain longer than this is refused, not walked. */
        const val MAX_REDIRECTS = 5
    }
}
