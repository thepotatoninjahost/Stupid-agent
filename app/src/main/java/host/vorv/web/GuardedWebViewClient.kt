package host.vorv.web

import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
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
    /**
     * 0.9.91: called with a plain reason when the page itself failed — a
     * network error, an HTTP error status, or a refused certificate.
     *
     * Before this, a page that failed to load was invisible: the tool
     * extracted an empty body and reported it as the page's text, and the
     * model carried on with a fact the page never gave.
     */
    private val onPageError: ((String) -> Unit)? = null,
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

    /** The main frame failed to load: the reason is reported, not swallowed. */
    override fun onReceivedError(
        view: WebView?,
        request: WebResourceRequest?,
        error: android.webkit.WebResourceError?,
    ) {
        super.onReceivedError(view, request, error)
        if (request?.isForMainFrame != true) return
        val code = error?.errorCode
        val description = error?.description?.toString()
        onPageError?.invoke(
            "the page did not load" +
                (description?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: "") +
                (code?.let { " (error $it)" } ?: ""),
        )
    }

    /** The server answered, but with an error status. */
    override fun onReceivedHttpError(
        view: WebView?,
        request: WebResourceRequest?,
        errorResponse: WebResourceResponse?,
    ) {
        super.onReceivedHttpError(view, request, errorResponse)
        if (request?.isForMainFrame != true) return
        val status = errorResponse?.statusCode
        val reason = errorResponse?.reasonPhrase
        onPageError?.invoke(
            "the server answered HTTP ${status ?: "?"}" +
                (reason?.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""),
        )
    }

    /** The certificate was refused: the load is cancelled, and the reason is reported. */
    override fun onReceivedSslError(
        view: WebView?,
        handler: android.webkit.SslErrorHandler?,
        error: android.net.http.SslError?,
    ) {
        handler?.cancel()
        onPageError?.invoke("the page's certificate was refused: ${error?.primaryError ?: "unknown"}")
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
        // WebResourceRequest carries the method and the headers, but never the
        // body: Android's own issue tracker records that there is no way to read
        // a POST body in shouldInterceptRequest (finding 160). Rebuilding a
        // form POST or an XHR as a bare GET dropped the body and made it
        // unauthenticated, so methods that carry a body are handed back to the
        // WebView (`null`: "the WebView will continue to load the resource as
        // usual"). The URL was checked by allow() above.
        val method = (request.method ?: "GET").uppercase()
        if (method !in PROXIED_METHODS) return null

        // Proxy through the caller's DNS-pinned client so the connection uses
        // EXACTLY the addresses that were checked.
        return try {
            var req = Request.Builder()
                .url(url.toString())
                .method(method, null)
            // The headers the WebView was going to send (cookies, authorization,
            // referer, user agent) belong to the request; a bare GET lost them.
            // Host, framing and encoding headers are OkHttp's to set: forwarding
            // the WebView's would duplicate or contradict its own.
            for ((name, value) in request.requestHeaders) {
                if (name.lowercase() in DROPPED_REQUEST_HEADERS) continue
                req = req.header(name, value)
            }
            var current = req.build()
            var hops = 0
            while (hops <= MAX_REDIRECTS) {
                val resp = client.newCall(current).execute()
                if (!resp.isRedirect) return webResponse(resp)
                val location = resp.header("Location")
                resp.close()
                if (location.isNullOrBlank()) {
                    return refusal(502, "Proxy failed", "redirect without a Location header")
                }
                if (hops == MAX_REDIRECTS) {
                    return refusal(502, "Proxy failed", "too many redirects")
                }
                val next = current.url.resolve(location)
                if (next == null || (next.scheme != "http" && next.scheme != "https")) {
                    onBlocked(next?.toString() ?: location)
                    return refusal(403, "Blocked", "redirect to a non-http(s) URL was blocked")
                }
                if (!allow(Uri.parse(next.toString()))) {
                    onBlocked(next.toString())
                    return refusal(403, "Blocked", "redirect blocked by Vorv network guard")
                }
                current = current.newBuilder().url(next).build()
                hops++
            }
            refusal(502, "Proxy failed", "too many redirects")
        } catch (e: Exception) {
            // A-10: never hand an allowed http(s) request back to the WebView.
            // Returning null makes the WebView fetch it itself with the system
            // resolver - the exact TOCTOU this client exists to close.
            // 0.9.93: name the cause. "proxy failed; the request was not
            // forwarded" alone is unactionable: it cannot be told apart from
            // a DNS refusal, a TLS failure or a read timeout, so nobody can
            // tell what to fix.
            android.util.Log.w("Vorv/GuardedWebView", "proxy failure for $url", e)
            refusal(
                502, "Proxy failed",
                "proxy failed; the request was not forwarded: " +
                    "${e.javaClass.simpleName}: ${e.message ?: "no message"}",
            )
        }
    }

    /**
     * The WebView-facing form of a proxied response.
     *
     * The body is read here and the Response closed before the WebView gets it:
     * WebResourceResponse offers no completion callback, so a stream left for the
     * WebView could hold its connection until a finalizer ran (finding 159). A
     * body over [MAX_PROXY_BYTES] is refused, never truncated.
     */
    private fun webResponse(resp: okhttp3.Response): WebResourceResponse {
        val contentType = resp.header("Content-Type") ?: "application/octet-stream"
        val (mime, charset) = contentType.split(";", limit = 2)
            .let { it[0].trim() to it.getOrNull(1)?.trim()?.removePrefix("charset=") }
        val headers = mutableMapOf<String, String>()
        for ((k, v) in resp.headers) headers[k] = v
        val bytes = resp.use { readBounded(it.body, MAX_PROXY_BYTES) }
        if (bytes == null) {
            return refusal(502, "Proxy failed", "response larger than $MAX_PROXY_BYTES bytes")
        }
        return WebResourceResponse(mime, charset, resp.code, resp.message, headers, ByteArrayInputStream(bytes))
    }

    /** null means the body is larger than [cap]; the response is closed by the caller. */
    private fun readBounded(body: okhttp3.ResponseBody?, cap: Int): ByteArray? {
        if (body == null) return ByteArray(0)
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        body.byteStream().use { input ->
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (out.size() + n > cap) return null
                out.write(buf, 0, n)
            }
        }
        return out.toByteArray()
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

        /** Bodies at or above this are refused rather than buffered or streamed. */
        const val MAX_PROXY_BYTES = 16 * 1024 * 1024

        /** Methods whose request has no body to lose, so the proxy can rebuild it. */
        val PROXIED_METHODS = setOf("GET", "HEAD", "OPTIONS")

        /** OkHttp sets these itself; forwarding the WebView's can duplicate or contradict them. */
        val DROPPED_REQUEST_HEADERS = setOf(
            "host", "connection", "content-length", "transfer-encoding",
            "accept-encoding", "upgrade", "keep-alive", "proxy-connection",
        )
    }
}
