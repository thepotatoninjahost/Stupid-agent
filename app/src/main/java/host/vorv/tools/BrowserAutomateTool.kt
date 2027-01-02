package host.vorv.tools

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import host.vorv.util.resumeOnce
import host.vorv.util.resumeOnceWithFailure
import host.vorv.web.GuardedWebViewClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * browser_automate — drive a real in-app WebView via JS injection
 * (audit finding C-4 hardening).
 *
 * v0.6.0 security posture:
 *  - URL scheme allowlist: only http/https loads, ever.
 *  - allowFileAccess / allowContentAccess / allowFileAccessFromFileURLs /
 *    allowUniversalAccessFromFileURLs all explicitly FALSE — no file:// or
 *    content:// reads.
 *  - Mixed content blocked (MIXED_CONTENT_NEVER_ALLOW).
 *  - JS snippets are built with Gson JSON string interpolation, not
 *    hand-rolled escaping (the old escape() missed backticks and ${}).
 *  - destroy() releases the WebView when the ViewModel clears (it previously
 *    leaked on activity recreation — audit performance section).
 *
 * v0.6.9 (audits H-3 + M-1) — per-navigation egress guard:
 *  - The OLD single pre-check on the initial URL left redirects and
 *    JS-initiated navigations completely unguarded. Now a GuardWebViewClient
 *    runs NetworkGuard.checkHostAllowed on EVERY navigation
 *    (shouldOverrideUrlLoading) and EVERY sub-resource request
 *    (shouldInterceptRequest — iframes, fetches, XHRs).
 *  - shouldInterceptRequest proxies the request through OkHttp wired to
 *    NetworkGuard.PublicDns — ONE resolution, checked against the private-
 *    network blocklist, used for the actual transfer. This closes the
 *    DNS-rebinding TOCTOU (M-1): the WebView can no longer connect to a
 *    different address than the one that was checked.
 *  - A blocked navigation fails the tool call with an honest error.
 */
/**
 * 0.9.91: a JavaScript result that never arrives is NOT the string "null".
 *
 * [android.webkit.WebView.evaluateJavascript] hands back the string "null"
 * when the script really returned null, and a Kotlin null when the script
 * could not run at all (the page is not loaded, the script threw, the WebView
 * is gone). Turning both into the string "null" made a broken page look like
 * an empty answer, and the model carried on with a fact it never got. A
 * missing result is a real failure with a reason.
 */
internal fun jsResultOrFail(result: String?): String =
    result ?: throw IllegalStateException(
        "the page's JavaScript returned no result — the script did not run " +
            "(the page may not be loaded, or the script threw)",
    )

/**
 * 0.9.96: `evaluateJavascript` hands back a JSON-ENCODED JavaScript value: a
 * string answer arrives quoted and escaped (`"NOT_FOUND"`, `"\"\"\""`), and
 * only `null` arrives bare.
 *
 * Every check in this tool must see the string itself. The old code compared
 * the RAW JSON, so:
 *  - `extracted == "NOT_FOUND"` could never be true (the value was
 *    `"NOT_FOUND"` WITH quotes) — a missing selector was returned to the model
 *    as the literal text `"NOT_FOUND"` instead of the honest error;
 *  - `extracted.isBlank()` could never be true for an empty page (an empty
 *    string arrives as `""`, two quote characters) — so the DOM-settle wait
 *    was dead code and the tool answered `ok = true` with an EMPTY output.
 *
 * That is the owner's symptom exactly: the page loads, the extraction returns
 * nothing, and Vorv cannot read the page it can see.
 */
internal fun jsString(result: String): String {
    val trimmed = result.trim()
    if (!trimmed.startsWith("\"")) return trimmed
    return try {
        JsonParser.parseString(trimmed).asString
    } catch (e: Exception) {
        trimmed.removeSurrounding("\"")
    }
}

/**
 * A-12: an explicit JSON null is a missing argument, not a crash. `get()`
 * returns JsonNull for `"action": null`, and JsonNull.asString throws.
 */
internal fun browserArg(input: JsonObject, name: String): String? =
    input.get(name)?.takeIf { !it.isJsonNull }?.asString

class BrowserAutomateTool(private val appContext: Context) : Tool {

    override val name = "browser_automate"
    override val description =
        "Automate a real in-app browser (http/https pages only). Actions: 'load' a URL, " +
        "'click' a CSS selector, 'type' text into a CSS selector, 'extract' text from the " +
        "page or a selector, 'run' JavaScript. Local file and private-network addresses are blocked."

    override val timeoutMs: Long get() = 35_000L
    override val maxCallsPerTask: Int get() = 15

    override fun schema() = JsonObject().apply {
        addProperty("type", "object")
        add("properties", JsonObject().apply {
            add("action", JsonObject().apply {
                addProperty("type", "string")
                addProperty("description", "One of: load | click | type | extract | run")
            })
            add("url", JsonObject().apply {
                addProperty("type", "string")
                addProperty("description", "Required for action=load. Full http(s) URL.")
            })
            add("selector", JsonObject().apply {
                addProperty("type", "string")
                addProperty("description", "CSS selector. Required for click/type; optional for extract.")
            })
            add("text", JsonObject().apply {
                addProperty("type", "string")
                addProperty("description", "Text to type. Required for action=type.")
            })
            add("js", JsonObject().apply {
                addProperty("type", "string")
                addProperty("description", "JavaScript expression to evaluate. Required for action=run. Must return a value.")
            })
        })
        add("required", com.google.gson.JsonArray().apply { add("action") })
    }

    /** The single guarded client — installed once, never replaced. */
    private val guardClient: GuardedWebViewClient by lazy {
        GuardedWebViewClient(::checkAllowed, ::noteBlocked, proxyClient, ::notePageError)
    }

    /**
     * 0.9.91: the reason the LAST page failed, if it did.
     *
     * The guarded client reports it; the actions read it. Without it, a page
     * that never loaded produced an empty extraction that looked like a real
     * (empty) page, and the model carried on with a fact it never got.
     */
    @Volatile
    private var lastPageError: String? = null

    /** Records why the page failed, so the next action can say so. */
    private fun notePageError(reason: String) {
        lastPageError = reason
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val webViewRef = AtomicReference<WebView?>(null)
    private val gson = Gson()

    /** A-14: serializes every call that drives the shared WebView. */
    private val browserMutex = kotlinx.coroutines.sync.Mutex()

    /**
     * OkHttp client used to proxy WebView requests (M-1): DNS resolution
     * goes through NetworkGuard.PublicDns — resolved once, checked against
     * the private-network blocklist, and used for the transfer. The WebView
     * cannot connect to a different address than the one that was checked.
     */
    internal val proxyClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .dns(NetworkGuard.PublicDns)
            // A-9: GuardedWebViewClient walks redirect hops so each one can be
            // checked against the policy; OkHttp must not follow them invisibly.
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    /**
     * The per-navigation egress guard (audits H-3 + M-1). Every navigation
     * and every sub-resource request is checked; sub-resources are proxied
     * through the DNS-pinned OkHttp client. The last block reason is
     * surfaced to the tool caller.
     */
    @Volatile private var lastBlockReason: String? = null

    /** True when allowed; records the reason when blocked. */
    internal fun checkAllowed(url: android.net.Uri): Boolean {
        val scheme = url.scheme?.lowercase()
        // A-11: a scheme-relative URL (`//host/path`) has a null scheme. The
        // old test included `scheme != null`, which is false for null, so the
        // whole condition was false and the URL passed. Only http(s) is allowed.
        if (scheme != "http" && scheme != "https") {
            lastBlockReason = "navigation to non-http(s) URL blocked: $url"
            return false
        }
        val host = url.host ?: ""
        return try {
            NetworkGuard.checkHostAllowed(host)
            true
        } catch (e: java.net.UnknownHostException) {
            lastBlockReason = e.message ?: "host blocked: $host"
            false
        }
    }

    /** Fallback when a request is refused without a reason of its own. */
    private fun noteBlocked(url: String) {
        if (lastBlockReason == null) lastBlockReason = "request blocked: $url"
    }

    /** The task whose browsing session this WebView currently holds. */
    private var sessionTaskId: String? = null

    /**
     * A new task starts with a clean browser (finding 157): cookies, localStorage
     * and session storage are process-wide, not per page, so the old shared
     * WebView let one task's site answer with another task's session. Within a
     * task the session is deliberately kept — a login flow spans several calls.
     */
    private fun beginSession(taskId: String) {
        if (sessionTaskId == taskId) return
        sessionTaskId = taskId
        try {
            val cookies = android.webkit.CookieManager.getInstance()
            cookies.removeAllCookies(null)
            cookies.flush()
            android.webkit.WebStorage.getInstance().deleteAllData()
            webViewRef.get()?.apply {
                clearHistory()
                clearFormData()
                clearCache(true)
                clearSslPreferences()
            }
        } catch (t: Throwable) {
            android.util.Log.w("Vorv/Browser", "could not clear the previous task's browsing state: ${t.message}")
        }
    }

    /** Lazily create the WebView on the MAIN thread — WebViews must never be touched off-main. */
    @SuppressLint("SetJavaScriptEnabled")
    private fun obtainWebView(): WebView {
        webViewRef.get()?.let { return it }
        val wv = WebView(appContext).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.blockNetworkImage = true
            // ---- C-4 hardening: no local file/content access, ever ----
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.allowFileAccessFromFileURLs = false
            settings.allowUniversalAccessFromFileURLs = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            // ---- H-3: the guarded client — every navigation checked ----
            webViewClient = guardClient
        }
        webViewRef.set(wv)
        return wv
    }

    override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult = withContext(Dispatchers.Main) {
        // A-14: one WebView and one loadPage hook are shared by every call.
        // Two concurrent calls used to replace each other's hook, so the first
        // waited out its 30 s timeout (or extracted the second page). Calls are
        // serialized here.
        browserMutex.withLock {
        beginSession(ctx.taskId)
        val t0 = System.currentTimeMillis()
        // A-12: this read is before the try, and JsonNull.asString throws — an
        // explicit `"action": null` escaped run() instead of failing honestly.
        val action = browserArg(input, "action")
            ?: return@withContext ToolResult(ok = false, output = "", error = "missing action",
                durationMs = System.currentTimeMillis() - t0)

        try {
            // 0.9.91: an action on a page that failed to load is refused with
            // the reason. The old code extracted an empty body and reported it
            // as the page's text.
            if (action.lowercase() != "load") {
                lastPageError?.let { why ->
                    return@withContext ToolResult(
                        ok = false, output = "",
                        error = "the page did not load: $why — load the page again before using it",
                        durationMs = System.currentTimeMillis() - t0,
                    )
                }
            }
            val output: String = when (action.lowercase()) {
                "load" -> {
                    val url = browserArg(input, "url")
                        ?: return@withContext ToolResult(ok = false, output = "",
                            error = "missing url for load", durationMs = System.currentTimeMillis() - t0)
                    val uri = android.net.Uri.parse(url)
                    val scheme = uri.scheme?.lowercase()
                    if (scheme != "http" && scheme != "https") {
                        return@withContext ToolResult(ok = false, output = "",
                            error = "Refusing to load URL with scheme '$scheme' — only http/https allowed.",
                            durationMs = System.currentTimeMillis() - t0)
                    }
                    // Initial pre-check (fast, honest failure before any load).
                    try {
                        NetworkGuard.checkHostAllowed(uri.host ?: "")
                    } catch (e: java.net.UnknownHostException) {
                        return@withContext ToolResult(ok = false, output = "",
                            error = e.message, durationMs = System.currentTimeMillis() - t0)
                    }
                    val wv = obtainWebView()
                    lastBlockReason = null
                    lastPageError = null
                    loadPage(wv, url)
                    // H-3: a redirect or JS navigation during the load may have
                    // been blocked by the guard client — surface it honestly.
                    lastBlockReason?.let { blocked ->
                        return@withContext ToolResult(ok = false, output = "",
                            error = "navigation blocked: $blocked",
                            durationMs = System.currentTimeMillis() - t0)
                    }
                    // 0.9.91: a page that failed to load must not look like a
                    // page that loaded and said nothing.
                    lastPageError?.let { why ->
                        return@withContext ToolResult(ok = false, output = "",
                            error = "$url did not load: $why",
                            durationMs = System.currentTimeMillis() - t0)
                    }
                    "Loaded $url. Page title: ${wv.title ?: "(none)"}"
                }
                "click" -> {
                    val selector = browserArg(input, "selector")
                        ?: return@withContext ToolResult(ok = false, output = "",
                            error = "missing selector for click", durationMs = System.currentTimeMillis() - t0)
                    val wv = obtainWebView()
                    val sel = gson.toJson(selector)
                    val result = evalJs(wv, "(function(){var el=document.querySelector($sel);if(!el){return 'NOT_FOUND'};el.click();return 'CLICKED';})()")
                    // 0.9.51: a missing element used to be reported as ok=true.
                    if (result == "NOT_FOUND") return@withContext ToolResult(
                        ok = false, output = "", error = "No element matches selector: $selector",
                        durationMs = System.currentTimeMillis() - t0,
                    )
                    result
                }
                "type" -> {
                    val selector = browserArg(input, "selector")
                        ?: return@withContext ToolResult(ok = false, output = "",
                            error = "missing selector for type", durationMs = System.currentTimeMillis() - t0)
                    val text = browserArg(input, "text")
                        ?: return@withContext ToolResult(ok = false, output = "",
                            error = "missing text for type", durationMs = System.currentTimeMillis() - t0)
                    val wv = obtainWebView()
                    val sel = gson.toJson(selector)
                    val txt = gson.toJson(text)
                    val result = evalJs(wv, "(function(){var el=document.querySelector($sel);if(!el){return 'NOT_FOUND'};el.value=$txt;el.dispatchEvent(new Event('input',{bubbles:true}));return 'TYPED';})()")
                    if (result == "NOT_FOUND") return@withContext ToolResult(
                        ok = false, output = "", error = "No element matches selector: $selector",
                        durationMs = System.currentTimeMillis() - t0,
                    )
                    result
                }
                "extract" -> {
                    val wv = obtainWebView()
                    val selector = input.get("selector")?.takeIf { !it.isJsonNull }?.asString
                    val js = if (selector.isNullOrBlank()) {
                        // 0.9.96: `innerText` is the RENDERED text and needs a
                        // laid-out page; this WebView is never attached to a
                        // window, so a client-rendered page (GitHub) had no
                        // rendered text at all and extracted as empty.
                        // `textContent` does not depend on layout.
                        "(document.body.innerText||document.body.textContent||'')"
                    } else {
                        val sel = gson.toJson(selector)
                        "(function(){var el=document.querySelector($sel);if(!el){return 'NOT_FOUND';}return el.innerText||el.textContent||'';})()"
                    }
                    // M-2 (code review, 2026-11): the cap now announces itself —
                    // a silently cut extraction reads as the COMPLETE page text.
                    val extracted = evalJs(wv, js)
                    if (selector != null && !selector.isNullOrBlank() && extracted == "NOT_FOUND") {
                        return@withContext ToolResult(
                            ok = false, output = "", error = "No element matches selector: $selector",
                            durationMs = System.currentTimeMillis() - t0,
                        )
                    }
                    // 0.9.93: a page that renders its content after the load
                    // event (React, GitHub) extracts as an empty string. Wait
                    // for the DOM instead of reporting "no content" for a page
                    // that has content.
                    val settled = if (extracted.isBlank()) awaitText(wv, js) else extracted
                    if (settled.isBlank()) {
                        return@withContext ToolResult(
                            ok = false, output = "",
                            error = "The page loaded but produced no readable text at ${wv.title ?: "the page"}. " +
                                "It may need scrolling, a login, or JavaScript that did not run.",
                            durationMs = System.currentTimeMillis() - t0,
                        )
                    }
                    capWithMarker(settled, MAX_OUTPUT_CHARS)
                }
                "run" -> {
                    val js = browserArg(input, "js")
                        ?: return@withContext ToolResult(ok = false, output = "",
                            error = "missing js for run", durationMs = System.currentTimeMillis() - t0)
                    val wv = obtainWebView()
                    capWithMarker(evalJs(wv, js), MAX_OUTPUT_CHARS)
                }
                else -> return@withContext ToolResult(ok = false, output = "",
                    error = "unknown action: $action", durationMs = System.currentTimeMillis() - t0)
            }

            ToolResult(
                ok = true,
                output = output,
                durationMs = System.currentTimeMillis() - t0,
                citation = Citation("exec", ctx.taskId, "browser iter ${ctx.iteration}"),
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult(ok = false, output = "", error = host.vorv.tools.FailureReason.sentence("browser_automate", e),
                durationMs = System.currentTimeMillis() - t0)
        }
        }
    }

    /**
     * Suspend until the page finishes loading. 30s hard timeout.
     * The GUARDED client stays installed — completion is detected through a
     * temporary onPageFinished hook layered on top (the guard keeps
     * intercepting navigations during and after the load).
     */
    private suspend fun loadPage(wv: WebView, url: String) = withTimeout(30_000) {
        try {
        suspendCancellableCoroutine { cont ->
            wv.webViewClient = completionClient(guardClient) { cont.resumeOnce(Unit) }
            wv.loadUrl(url)
            cont.invokeOnCancellation { wv.stopLoading() }
        }
        } finally {
            wv.webViewClient = guardClient
        }
    }

    /**
     * Suspend until JS evaluation returns. 15s timeout.
     *
     * 0.9.91: a JavaScript result that never arrives is NOT the string
     * "null". [android.webkit.WebView.evaluateJavascript] hands back the
     * string "null" when the script really returned null, and a Kotlin null
     * when the script could not run at all (the page is not loaded, the script
     * threw, the WebView is gone). The old code turned both into the string
     * "null", so a broken page looked like an empty answer and the model
     * carried on with a fact it never got. A missing result is now a real
     * failure with a reason.
     */
    private suspend fun evalJs(wv: WebView, js: String): String = withTimeout(15_000) {
        suspendCancellableCoroutine { cont ->
            wv.evaluateJavascript(js) { result ->
                // 0.9.92: the callback arrives on the WebView's thread, and it
                // may arrive after STOP cancelled this coroutine. `cont.resume`
                // on a cancelled continuation throws IllegalStateException —
                // on a callback thread that is an uncaught exception and the
                // process dies. resumeOnce drops the late answer instead.
                val value = try {
                    jsString(jsResultOrFail(result))
                } catch (e: IllegalStateException) {
                    cont.resumeOnceWithFailure(e)
                    return@evaluateJavascript
                }
                cont.resumeOnce(value)
            }
            cont.invokeOnCancellation { /* evaluateJavascript has no cancel; timeout leaves it inert */ }
        }
    }

    /**
     * The temporary completion client layered over the guard.
     *
     * A-13: the guard is installed once and never replaced. This hook only
     * watches for the load to finish and delegates every other callback, so a
     * future guard callback (SSL error, safe browsing, ...) is not lost.
     *
     * 0.9.93: the error callbacks are delegated too. Without them a page the
     * proxy refused with a 502 "loaded" successfully, and the extraction then
     * returned the refusal text as if it were the page's content.
     */
    internal fun completionClient(
        original: GuardedWebViewClient,
        onFinished: () -> Unit,
    ): WebViewClient = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(
            view: WebView?, request: WebResourceRequest?,
        ): Boolean = original.shouldOverrideUrlLoading(view, request)

        override fun shouldInterceptRequest(
            view: WebView?, request: WebResourceRequest?,
        ): WebResourceResponse? = original.shouldInterceptRequest(view, request)

        override fun onPageFinished(view: WebView?, finishedUrl: String?) {
            onFinished()
        }

        override fun onReceivedError(
            view: WebView?,
            request: WebResourceRequest?,
            error: android.webkit.WebResourceError?,
        ) {
            original.onReceivedError(view, request, error)
        }

        @Suppress("DEPRECATION")
        override fun onReceivedError(
            view: WebView?,
            errorCode: Int,
            description: String?,
            failingUrl: String?,
        ) {
            original.onReceivedError(view, errorCode, description, failingUrl)
        }

        override fun onReceivedHttpError(
            view: WebView?,
            request: WebResourceRequest?,
            errorResponse: WebResourceResponse?,
        ) {
            original.onReceivedHttpError(view, request, errorResponse)
        }

        override fun onReceivedSslError(
            view: WebView?,
            handler: android.webkit.SslErrorHandler?,
            error: android.net.http.SslError?,
        ) {
            original.onReceivedSslError(view, handler, error)
        }
    }

    /**
     * 0.9.93: retry the extraction for a few seconds while the page renders.
     *
     * `onPageFinished` fires when the load event fires, which on a React
     * page (GitHub among them) is before the text is in the DOM. The first
     * extraction is then empty and the tool reported "the page has no
     * content". This polls the same script until it returns something.
     */
    private suspend fun awaitText(wv: WebView, js: String): String =
        awaitText { evalJs(wv, js) }

    /**
     * The polling itself, separated from the WebView so it can be tested.
     *
     * The first extraction is often empty because the page has not rendered
     * yet; the text arrives a moment later. This polls until the extraction
     * says something, and gives up honestly when it never does.
     */
    internal suspend fun awaitText(extract: suspend () -> String): String {
        repeat(DOM_WAIT_ATTEMPTS) {
            delay(DOM_WAIT_INTERVAL_MS)
            val again = Attempt.of("reading the page text") { extract() } ?: return@repeat
            if (again.isNotBlank()) return again
        }
        return ""
    }

    /** Release the WebView. Called from ViewModel.onCleared(). */
    fun destroy() {
        mainHandler.post {
            webViewRef.get()?.let { wv ->
                runCatching {
                    wv.stopLoading()
                    wv.loadUrl("about:blank")
                    wv.clearHistory()
                    wv.destroy()
                }
            }
            webViewRef.set(null)
        }
    }

    internal companion object {
        /**
         * M-2 (code review, 2026-11): 6 000 before, same number now — but
         * [capWithMarker] appends the honest truncation marker instead of
         * silently cutting the extraction.
         */
        const val MAX_OUTPUT_CHARS = 6_000

        /** 0.9.93: how long to wait for a page to render its text. */
        const val DOM_WAIT_ATTEMPTS = 6
        const val DOM_WAIT_INTERVAL_MS = 500L
    }
}
