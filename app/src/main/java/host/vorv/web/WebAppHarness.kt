package host.vorv.web

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import host.vorv.tools.NetworkGuard
import host.vorv.util.resumeOnce
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Opens a built app inside Vorv, the way a user would, and exercises it.
 *
 * This is the difference between "the unit tests pass" and "the app works when
 * you open it". The project directory is served over loopback (so `fetch`,
 * modules and relative URLs behave as they will for the user), loaded into a
 * real Chromium WebView on the phone, driven by a script the model wrote, and
 * judged by [WebVerdict] — including any JavaScript error the page logged.
 *
 * Scope, stated plainly: this proves web apps (HTML/CSS/JS). It cannot launch
 * an Android APK's UI — force-stopping and driving another app needs either a
 * JVM to build the APK or accessibility privileges to puppet its screens.
 */
class WebAppHarness(private val context: Context) {

    /**
     * The client the guarded WebView fetches through: DNS through
     * [NetworkGuard.PublicDns] (so the connection uses the vetted address) and
     * no redirect following (a redirect is a new host and must be re-checked,
     * not followed blindly).
     */
    private val guardedClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .dns(NetworkGuard.PublicDns)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    data class Result(val verdict: WebVerdict, val screenshot: File?, val url: String)

    /**
     * @param projectDir the built app's directory (must contain index.html)
     * @param entry relative entry file, default index.html
     * @param script JavaScript evaluated in the page; it must *return* an
     *        object `{ok:Boolean, checks:[{name,pass,detail}]}`.
     * @param screenshot when true, a PNG of the rendered page is written next
     *        to the project so the user can see what was on screen.
     */
    suspend fun verify(
        projectDir: File,
        entry: String = "index.html",
        script: String,
        timeoutMs: Long = 20_000,
        screenshot: Boolean = true,
    ): Result {
        require(projectDir.isDirectory) { "no such project directory: $projectDir" }
        val server = LocalAppServer(projectDir).start()
        val url = server.baseUrl + entry.trimStart('/')
        return try {
            withTimeoutOrNull(timeoutMs) { drive(server, url, script, projectDir, screenshot) }
                ?: Result(
                    WebVerdict(
                        ok = false, checks = emptyList(), consoleErrors = emptyList(),
                        reason = "the page did not finish loading and answering within ${timeoutMs}ms",
                    ),
                    null, url,
                )
        } finally {
            server.close()
        }
    }

    private suspend fun drive(
        server: LocalAppServer,
        url: String,
        script: String,
        projectDir: File,
        screenshot: Boolean,
    ): Result = withContext(Dispatchers.Main) {
        // onBlocked runs on a WebView IO thread, never the main thread.
        val errors: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val loaded = AtomicBoolean(false)
        val view = createWebView(errors)
        val base = Uri.parse(server.baseUrl)
        try {
            val pageLoaded = suspendCancellableCoroutine { cont ->
                // H-3: the harness now guards sub-resources too. The origin
                // rule is the ONLY thing that may pass: PublicDns refuses the
                // loopback origin, so a same-origin fetch fails and returns
                // null, which lets the WebView fetch its own app itself.
                view.webViewClient = object : GuardedWebViewClient(
                    allow = { target -> LocalAppOrigin.allows(target, base) },
                    onBlocked = { blocked -> errors += "blocked by Vorv network guard: $blocked" },
                    client = guardedClient,
                ) {
                    override fun onPageFinished(v: WebView?, u: String?) {
                        if (loaded.compareAndSet(false, true)) cont.resumeOnce(true)
                    }

                    override fun shouldOverrideUrlLoading(v: WebView?, r: WebResourceRequest?): Boolean {
                        // Unchanged: navigation stays inside the app's origin.
                        val target = r?.url?.toString() ?: return true
                        return !target.startsWith(server.baseUrl)
                    }

                    override fun onReceivedError(
                        v: WebView?, r: WebResourceRequest?, e: android.webkit.WebResourceError?,
                    ) {
                        if (r?.isForMainFrame == true) {
                            errors += "main frame failed to load: ${e?.description ?: "unknown"}"
                            if (loaded.compareAndSet(false, true)) cont.resumeOnce(false)
                        }
                    }
                }
                view.loadUrl(url)
                cont.invokeOnCancellation { loaded.set(true) }
            }

            val answer = if (!pageLoaded) {
                null
            } else {
                evaluateQuietly(view, wrap(script))
            }
            val shot = if (screenshot) capture(view, projectDir, errors) else null
            val verdict = WebVerdict.fromEvaluation(
                answer,
                errors.toList(),
                shot?.let { "screenshot: ${it.name}" },
            )
            Result(verdict, shot, url)
        } finally {
            (view.parent as? android.view.ViewGroup)?.removeView(view)
            view.destroy()
        }
    }

    /**
     * Wraps the model's script so a throw becomes data instead of silence, and
     * so the harness always receives a JSON string to parse.
     */
    private fun wrap(script: String): String = """
        (function () {
          try {
            var r = (function () { $script })();
            if (r === undefined) return JSON.stringify({error: 'test script returned nothing'});
            return typeof r === 'string' ? r : JSON.stringify(r);
          } catch (e) {
            return JSON.stringify({error: String((e && e.stack) || (e && e.message) || e)});
          }
        })()
    """.trimIndent()

    /**
     * 0.9.92: a late callback must not crash the app.
     *
     * The value comes back on the WebView's own thread, long after the
     * harness coroutine may have been cancelled (the owner pressed STOP, or
     * the 20 s timeout fired). Resuming a cancelled continuation is a double
     * completion: kotlinx.coroutines throws IllegalStateException, and on
     * that callback thread nothing catches it — the process dies. [resumeOnce]
     * drops the late answer instead.
     */
    private suspend fun evaluateQuietly(view: WebView, js: String): String? =
        suspendCancellableCoroutine { cont ->
            view.evaluateJavascript(js) { value -> cont.resumeOnce(value) }
        }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(errors: MutableList<String>): WebView =
        WebView(context).apply {
        setBackgroundColor(android.graphics.Color.WHITE)
        settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            // File and content origins are closed here; the network is closed by
            // the WebViewClient below (shouldInterceptRequest), because these
            // settings do not cover fetch() from page code.
            allowFileAccess = false
            allowContentAccess = false
            allowFileAccessFromFileURLs = false
            allowUniversalAccessFromFileURLs = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            cacheMode = WebSettings.LOAD_NO_CACHE
        }
        webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(m: ConsoleMessage): Boolean {
                if (m.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                    errors += "${m.message()} (${m.sourceId()}:${m.lineNumber()})"
                }
                return true
            }
        }
        measure(1080, 1920)
        layout(0, 0, 1080, 1920)
    }

    /**
     * Renders the page to a PNG the user can actually look at.
     *
     * The draw stays on the main thread (the caller is already there): posting
     * it would let the bitmap be read before anything was painted, and a blank
     * "proof" screenshot is worse than none. The PNG encode does not stay
     * there — a 1080x1920 encode and disk write is hundreds of milliseconds.
     * A failure is appended to [errors] so the verdict says "screenshot failed"
     * instead of the model silently getting no picture it asked for.
     */
    private suspend fun capture(view: WebView, projectDir: File, errors: MutableList<String>): File? {
        val bitmap = try {
            Bitmap.createBitmap(1080, 1920, Bitmap.Config.ARGB_8888)
        } catch (e: Exception) {
            errors += "screenshot failed: ${e.javaClass.simpleName}: ${e.message ?: "no message"}"
            return null
        }
        try {
            view.draw(Canvas(bitmap))
        } catch (e: Exception) {
            bitmap.recycle()
            errors += "screenshot failed while drawing: ${e.javaClass.simpleName}: ${e.message ?: "no message"}"
            return null
        }
        return withContext(Dispatchers.IO) {
            try {
                val out = File(projectDir, "test-screenshot.png")
                FileOutputStream(out).use { bitmap.compress(Bitmap.CompressFormat.PNG, 90, it) }
                out
            } catch (e: Exception) {
                errors += "screenshot failed while encoding: ${e.javaClass.simpleName}: ${e.message ?: "no message"}"
                null
            } finally {
                bitmap.recycle()
            }
        }
    }

    /**
     * A refused subresource. The body names the target so a failed test says
     * what the page tried to reach instead of "net::ERR_FAILED".
     */
    private fun blockedRequest(target: String): WebResourceResponse = WebResourceResponse(
        "text/plain",
        "utf-8",
        403,
        "Blocked",
        mapOf("X-Vorv-Blocked" to "1"),
        ByteArrayInputStream(
            "vorv harness: blocked request to $target — only the tested app's own origin is reachable"
                .toByteArray(),
        ),
    )
}

/**
 * H-3: which requests the harness lets through. This is an ORIGIN test, never a
 * string prefix: `http://127.0.0.1:<port>@evil.example/x` starts with
 * `http://127.0.0.1:<port>` but its host is `evil.example`.
 *
 * #161: an origin is scheme + host + port. Comparing only host and port let
 * `https://127.0.0.1:<port>/…` count as an http app's own origin.
 *
 * `data:`, `blob:` and `about:` are allowed because a page under test
 * legitimately uses them as sub-resources and they never touch the network.
 * Every other non-http(s) scheme (`file:`, `content:`, `intent:`, …) is
 * refused: the WebView settings already bar them, and this rule must not leave
 * them to a second line of defence that a future settings change could open.
 */
internal object LocalAppOrigin {
    private val localOnly = setOf("data", "blob", "about")

    fun allows(url: Uri, base: Uri): Boolean {
        val scheme = url.scheme?.lowercase() ?: return false
        if (scheme in localOnly) return true
        if (scheme != "http" && scheme != "https") return false
        if (scheme != base.scheme?.lowercase()) return false
        return url.host == base.host && url.port == base.port
    }
}
