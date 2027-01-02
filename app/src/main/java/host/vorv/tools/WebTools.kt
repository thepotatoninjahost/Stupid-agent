package host.vorv.tools

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import host.vorv.BuildConfig
import host.vorv.data.DEFAULT_SEARCH_PAGE
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * One result read from a search results page by the in-app browser.
 */
internal data class SearchHit(
    val title: String,
    val url: String,
    val snippet: String,
)

/** The results page address. A blank value means [DEFAULT_SEARCH_PAGE]. */
fun interface SearchPageSource {
    suspend fun url(): String
}

/**
 * Loads a search page in Vorv's own browser and returns the JSON string its
 * scraper produced. An interface so the tool can be tested without a WebView.
 */
fun interface SearchBrowser {
    suspend fun results(url: String, ctx: ToolContext): String
}

/**
 * web_search — search the web through Vorv's own browser.
 *
 * It opens the search page the owner set in Setup, adds the query as `?q=`,
 * and reads the result links from the rendered page. No key, no account and
 * no third-party search API are involved. The model then uses web_fetch to
 * read any result. If the page shows a bot check or no links, the tool says
 * so instead of inventing results.
 */
class WebSearchTool(
    private val browser: SearchBrowser,
    private val page: SearchPageSource,
) : Tool {
    override val name = "web_search"
    override val description =
        "Search the web through Vorv's own browser using the search page set in Setup. " +
        "Returns result titles, URLs and snippets; no key or account is needed. " +
        "Use web_fetch to read a result."

    override val timeoutMs: Long get() = 60_000L
    override val maxCallsPerTask: Int get() = 10

    override fun schema() = JsonObject().apply {
        addProperty("type", "object")
        add("properties", JsonObject().apply {
            add("query", JsonObject().apply {
                addProperty("type", "string")
                addProperty("description", "Search query.")
            })
            add("num", JsonObject().apply {
                addProperty("type", "integer")
                addProperty("description", "Max results, 1-20. Default 5.")
            })
        })
        add("required", com.google.gson.JsonArray().apply { add("query") })
    }

    override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult = withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        // A-7: an explicit JSON null is not an absent member; JsonNull.asString
        // throws and escaped as a tool crash instead of this honest failure.
        val query = input.get("query")?.takeIf { !it.isJsonNull }?.asString
            ?: return@withContext ToolResult(ok = false, output = "", error = "missing query",
                durationMs = System.currentTimeMillis() - t0)
        val requestedNum = input.get("num")?.takeIf { !it.isJsonNull }?.asInt ?: 5
        val num = requestedNum.coerceIn(1, 20)
        val numNote = if (requestedNum != num) {
            "You asked for $requestedNum results; this search accepts 1-20, so it returned at most $num."
        } else {
            ""
        }

        val configured = page.url().trim().ifBlank { DEFAULT_SEARCH_PAGE }
        val url = buildSearchUrl(configured, query)
            ?: return@withContext ToolResult(
                ok = false,
                output = "",
                error = "The search page address in Setup is not a valid http(s) URL: $configured",
                durationMs = System.currentTimeMillis() - t0,
            )

        val raw = try {
            browser.results(url, ctx)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            return@withContext ToolResult(
                ok = false, output = "", error = host.vorv.tools.FailureReason.sentence("web_search", e),
                durationMs = System.currentTimeMillis() - t0,
            )
        }
        val parsed = parseSearchResultsDetailed(raw)
        if (parsed.error != null) {
            return@withContext ToolResult(
                ok = false,
                output = "",
                error = "web_search failed: the search page returned an unreadable result — " +
                    "${parsed.error}. No results were read; the page may be a bot check or " +
                    "the results scraper may have broken.",
                durationMs = System.currentTimeMillis() - t0,
            )
        }
        val hits = parsed.hits.distinctBy { it.url }.take(num)
        if (hits.isEmpty()) {
            val noResults = "No results for '$query' on $configured. The page may be a bot check or may show no links."
            return@withContext ToolResult(
                ok = true,
                output = if (numNote.isBlank()) noResults else "$noResults\n$numNote",
                durationMs = System.currentTimeMillis() - t0,
            )
        }
        val sb = StringBuilder("Searched $url")
        if (numNote.isNotBlank()) sb.appendLine().append(numNote)
        hits.forEach { hit ->
            sb.appendLine()
            sb.appendLine("• ${hit.title}")
            sb.appendLine("  URL: ${hit.url}")
            if (hit.snippet.isNotBlank()) sb.appendLine("  ${hit.snippet.take(300)}")
        }
        ToolResult(
            ok = true,
            output = sb.toString().trim(),
            durationMs = System.currentTimeMillis() - t0,
            citation = Citation("web", hits.first().url, "web"),
        )
    }
}

/**
 * Builds the results URL. `q` is the query parameter normal results pages
 * accept; an address without a scheme is treated as https.
 */
internal fun buildSearchUrl(page: String, query: String): String? {
    val raw = page.trim().ifBlank { DEFAULT_SEARCH_PAGE }
    val withScheme = if ("://" in raw) raw else "https://$raw"
    val parsed = withScheme.toHttpUrlOrNull() ?: return null
    return parsed.newBuilder().addQueryParameter("q", query).build().toString()
}

/**
 * Reads the JSON the in-page scraper returns. `evaluateJavascript` returns a
 * quoted string when the script returns a string, so both forms are accepted.
 * Bad entries are dropped; the caller sees only real http(s) links.
 */
internal data class SearchParseResult(
    val hits: List<SearchHit>,
    /** Non-null when the browser reply was not readable scraper JSON. */
    val error: String?,
)

/**
 * Finding 12: separates a real empty list (`[]`) from a broken/blank reply.
 * The latter is an error with its cause, never "the web had no results".
 */
internal fun parseSearchResultsDetailed(raw: String): SearchParseResult {
    val text = raw.trim()
    if (text.isEmpty()) return SearchParseResult(emptyList(), "the browser returned an empty reply")
    if (text == "null") return SearchParseResult(emptyList(), "the browser returned null scraper data")
    val json = try {
        val e = JsonParser.parseString(text)
        if (e.isJsonPrimitive && e.asJsonPrimitive.isString) e.asString else text
    } catch (e: Exception) {
        Attempt.note("read the search page result", e)
        return SearchParseResult(
            emptyList(),
            "the reply was not valid JSON (${e.javaClass.simpleName}: ${e.message ?: "no message"})",
        )
    }
    val arr = try {
        val parsed = JsonParser.parseString(json)
        if (!parsed.isJsonArray) {
            return SearchParseResult(
                emptyList(),
                "the reply was JSON but not a list of results (${parsed.javaClass.simpleName})",
            )
        }
        parsed.asJsonArray
    } catch (e: Exception) {
        Attempt.note("read the search page result", e)
        return SearchParseResult(
            emptyList(),
            "the reply could not be parsed (${e.javaClass.simpleName}: ${e.message ?: "no message"})",
        )
    }
    val hits = arr.mapNotNull { el ->
        val o = el.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
        val u = o.get("u")?.takeIf { !it.isJsonNull }?.asString ?: return@mapNotNull null
        if (!u.startsWith("http://") && !u.startsWith("https://")) return@mapNotNull null
        SearchHit(
            title = o.get("t")?.takeIf { !it.isJsonNull }?.asString.orEmpty().ifBlank { u },
            url = u,
            snippet = o.get("s")?.takeIf { !it.isJsonNull }?.asString.orEmpty(),
        )
    }
    return SearchParseResult(hits, null)
}

internal fun parseSearchResults(raw: String): List<SearchHit> =
    parseSearchResultsDetailed(raw).hits

/**
 * Runs inside the loaded results page. Result containers of common engines
 * come first; otherwise every link is considered. Only http(s) links with
 * readable text survive, and the list is capped so the tool output stays
 * under the browser's 6 000-character ceiling.
 */
internal val SEARCH_RESULTS_JS = """
(function(){
  function clean(s){return (s||'').replace(/\s+/g,' ').trim()}
  var out=[], seen={};
  var strong=document.querySelectorAll('.result__a, .result__title a, .b_algo h2 a, #search a[href], .g a[href]');
  var anchors=strong.length?strong:document.querySelectorAll('a[href]');
  for(var i=0;i<anchors.length&&out.length<20;i++){
    var a=anchors[i], u=a.href||'';
    if(!/^https?:\/\//i.test(u)) continue;
    // DuckDuckGo wraps results as //duckduckgo.com/l/?uddg=<target>; unwrap it
    // so the model fetches the result itself, not the redirect.
    if(u.indexOf('uddg=')>0){try{var target=new URL(u).searchParams.get('uddg');if(target)u=target;}catch(e){}}
    if(seen[u]) continue;
    var t=clean(a.innerText);
    if(t.length<3) continue;
    var box=a.closest('.result, .b_algo, .g, li')||a.parentElement;
    var s=box?clean(box.innerText):'';
    if(s.length>300) s=s.slice(0,300);
    seen[u]=1;
    out.push({t:t.slice(0,200),u:u,s:s});
  }
  return JSON.stringify(out);
})()
""".trimIndent()

/**
 * A-5: read a response body with a hard byte budget. Returns null when the body
 * is larger than [cap] (declared or actually streamed), so the caller can fail
 * honestly instead of buffering it.
 */
internal fun readBodyCapped(body: okhttp3.ResponseBody?, cap: Long): String? {
    if (body == null) return ""
    if (body.contentLength() > cap) return null
    val out = java.io.ByteArrayOutputStream()
    val buf = ByteArray(16 * 1024)
    body.byteStream().use { input ->
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (out.size().toLong() + n > cap) return null
            out.write(buf, 0, n)
        }
    }
    return out.toString("UTF-8")
}

/**
 * web_fetch — fetch a URL and return clean text content.
 *
 * v0.6.0 hardening:
 *  - response size capped (2 MB streamed; Content-Length precheck) — the old
 *    res.body?.string() could OOM the process on a huge body (audit H-8)
 *  - private/loopback/link-local egress blocked via NetworkGuard.PublicDns
 *    (SSRF guard: no localhost, LAN, or metadata endpoints)
 *  - #158: redirects are followed by this tool, not by OkHttp, and every hop
 *    is checked before the next request. OkHttp skips Dns for an IP literal
 *    and follows redirects below every check an application can make.
 *  - content-type allowlist — binary bodies are refused with an honest error
 *  - HTML-to-text via jsoup instead of regex (audit L-4)
 *  - versioned User-Agent (audit I-4)
 */
class WebFetchTool(
    client: OkHttpClient? = null,
    /**
     * #158: checked for the first URL and every redirect hop BEFORE the next
     * request is made. Production uses [NetworkGuard]; a test that must reach
     * a MockWebServer on loopback passes a permissive lambda instead.
     */
    private val checkHost: (String) -> Unit = { NetworkGuard.checkHostAllowed(it) },
    /**
     * The host whose 404 triggers the GitHub raw fallback. Production uses the
     * raw CDN; a test points it at its own server so the whole fallback path
     * can be exercised.
     */
    private val rawGitHubHost: String = "raw.githubusercontent.com",
    /**
     * Where the fallback URL is built. Production uses github.com; a test
     * points it at its own server.
     */
    private val githubBase: String = "https://github.com",
) : Tool {
    override val name = "web_fetch"
    override val description =
        "Fetch an http/https URL and return its text content (HTML stripped via jsoup). " +
        "Text and JSON content types only; responses over 2 MB are refused. " +
        "Private/localhost addresses are blocked. Use after web_search to read page content."

    override val timeoutMs: Long get() = 45_000L
    override val maxCallsPerTask: Int get() = 8

    override fun schema() = JsonObject().apply {
        addProperty("type", "object")
        add("properties", JsonObject().apply {
            add("url", JsonObject().apply {
                addProperty("type", "string")
                addProperty("description", "URL to fetch (http or https).")
            })
        })
        add("required", com.google.gson.JsonArray().apply { add("url") })
    }

    /**
     * #158: redirects are followed by [run], not by OkHttp. OkHttp follows them
     * inside RetryAndFollowUpInterceptor, below every check this tool can make,
     * so the client must not follow them itself.
     */
    private val client: OkHttpClient = (client ?: defaultClient())
        .newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult = withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        // A-7: an explicit JSON null must read as a missing url, not crash.
        val rawUrl = input.get("url")?.takeIf { !it.isJsonNull }?.asString
            ?: return@withContext ToolResult(ok = false, output = "", error = "missing url",
                durationMs = System.currentTimeMillis() - t0)

        // 0.9.93: a model often hands over a URL with a stray space or a
        // trailing slash. GitHub's raw CDN answers 404 for a path that does
        // not exist, and a trailing slash is exactly that — the same file
        // without the slash returns 200. Normalising here is the difference
        // between "that file does not exist" and "GitHub is broken".
        val url = normaliseUrl(rawUrl)

        val scheme = url.substringBefore("://").lowercase()
        if (scheme != "http" && scheme != "https") {
            return@withContext ToolResult(ok = false, output = "",
                error = "Refusing URL with scheme '$scheme' — only http/https are allowed.",
                durationMs = System.currentTimeMillis() - t0)
        }

        try {
            var req = Request.Builder().url(url)
                .addHeader("User-Agent", "Vorv/${BuildConfig.VERSION_NAME} (Android; local-first agent)")
                .build()
            var hops = 0
            var response = executeChecked(req)
            while (response.isRedirect) {
                val location = response.header("Location")
                response.close()
                if (location.isNullOrBlank()) {
                    return@withContext ToolResult(ok = false, output = "",
                        error = "HTTP redirect without a Location header",
                        durationMs = System.currentTimeMillis() - t0)
                }
                if (hops >= MAX_REDIRECTS) {
                    return@withContext ToolResult(ok = false, output = "",
                        error = "Refusing to follow more than $MAX_REDIRECTS redirects.",
                        durationMs = System.currentTimeMillis() - t0)
                }
                val next = req.url.resolve(location)
                    ?: return@withContext ToolResult(ok = false, output = "",
                        error = "Refusing a redirect to an unparseable URL: $location",
                        durationMs = System.currentTimeMillis() - t0)
                if (next.scheme != "http" && next.scheme != "https") {
                    return@withContext ToolResult(ok = false, output = "",
                        error = "Refusing a redirect to a non-http(s) URL: $next",
                        durationMs = System.currentTimeMillis() - t0)
                }
                req = req.newBuilder().url(next).build()
                hops++
                response = executeChecked(req)
            }
            response.use { res ->
                if (!res.isSuccessful) {
                    // 0.9.93: name the URL. A bare "HTTP 404" cannot be told
                    // apart from "wrong path" or "wrong host", and the model
                    // then blames the site instead of retrying.
                    val failed = res.request.url.toString()
                    val fallback = if (res.code == 404) githubRawFallback(failed) else null
                    if (fallback != null) {
                        // The fallback is a second try, not a second policy: the
                        // same host checks and the same caps apply. Every failure
                        // here is written down — a swallowed one would look like
                        // "GitHub has no such file".
                        val alt = try {
                            Request.Builder().url(fallback)
                                .addHeader("User-Agent", "Vorv/${BuildConfig.VERSION_NAME} (Android; local-first agent)")
                                .build()
                        } catch (e: Exception) {
                            Attempt.note("building the GitHub raw fallback request for $fallback", e)
                            null
                        }
                        if (alt != null) {
                            val altRes = try {
                                fetchFollowingRedirects(alt)
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                Attempt.note("fetching the GitHub raw fallback $fallback", e)
                                null
                            }
                            if (altRes != null && altRes.isSuccessful) {
                                altRes.use { good ->
                                    val altType = good.header("Content-Type")?.lowercase() ?: ""
                                    if (altType.isBlank() || isTextual(altType)) {
                                        val altRaw = readCapped(good.body?.byteStream(), MAX_BYTES)
                                        val altIsHtml = altType.contains("html") ||
                                            (altType.isBlank() && altRaw.trimStart().startsWith("<"))
                                        val altClean = if (altIsHtml) htmlToText(altRaw) else altRaw
                                        return@withContext ToolResult(
                                            ok = true,
                                            output = capWithMarker(altClean, MAX_OUTPUT_CHARS),
                                            durationMs = System.currentTimeMillis() - t0,
                                            citation = Citation("web", good.request.url.toString(), "url"),
                                        )
                                    }
                                }
                            } else {
                                altRes?.close()
                            }
                        }
                    }
                    return@withContext ToolResult(ok = false, output = "",
                        error = "HTTP ${res.code} for $failed",
                        durationMs = System.currentTimeMillis() - t0)
                }
                // Precheck declared size before buffering anything.
                val contentLength = res.header("Content-Length")?.toLongOrNull() ?: -1
                if (contentLength > MAX_BYTES) {
                    return@withContext ToolResult(ok = false, output = "",
                        error = "Response too large ($contentLength bytes, cap $MAX_BYTES) — refusing to fetch.",
                        durationMs = System.currentTimeMillis() - t0)
                }
                val contentType = res.header("Content-Type")?.lowercase() ?: ""
                if (contentType.isNotBlank() && !isTextual(contentType)) {
                    return@withContext ToolResult(ok = false, output = "",
                        error = "Refusing non-textual content type '$contentType'.",
                        durationMs = System.currentTimeMillis() - t0)
                }

                val raw = readCapped(res.body?.byteStream(), MAX_BYTES)
                val isHtml = contentType.contains("html") ||
                    (contentType.isBlank() && raw.trimStart().startsWith("<"))
                val clean = if (isHtml) htmlToText(raw) else raw
                ToolResult(
                    ok = true,
                    // M-2 (code review, 2026-11): the 8 000-char cap now
                    // announces itself — a silently cut page reads as the
                    // COMPLETE text to the model.
                    output = capWithMarker(clean, MAX_OUTPUT_CHARS),
                    durationMs = System.currentTimeMillis() - t0,
                    citation = Citation("web", res.request.url.toString(), "url"),
                )
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: IOException) {
            ToolResult(ok = false, output = "", error = host.vorv.tools.FailureReason.sentence("web_fetch", e),
                durationMs = System.currentTimeMillis() - t0)
        } catch (e: Exception) {
            ToolResult(ok = false, output = "", error = host.vorv.tools.FailureReason.sentence("web_fetch", e),
                durationMs = System.currentTimeMillis() - t0)
        }
    }

    /**
     * 0.9.93: `raw.githubusercontent.com` answers 404 for a path it does not
     * have, while the same file under `github.com/<owner>/<repo>/raw/<ref>/<path>`
     * is served by a different route. When the raw host 404s, try the other
     * route once before reporting failure. Verified: the github.com route
     * answers 302 to the raw host and the raw host then answers 200.
     *
     * Returns null when the URL is not a raw GitHub URL, so the caller only
     * retries for that one host.
     */
    internal fun githubRawFallback(failed: String): String? {
        val parsed = failed.toHttpUrlOrNull() ?: return null
        if (parsed.host != rawGitHubHost) return null
        val segments = parsed.pathSegments.filter { it.isNotEmpty() }
        if (segments.size < 4) return null
        val (owner, repo, ref) = segments
        val path = segments.drop(3).joinToString("/")
        return "$githubBase/$owner/$repo/raw/$ref/$path"
    }

    private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .dns(NetworkGuard.PublicDns)
        // 0.9.93: the app vets every address itself (NetworkGuard). A system
        // proxy or VPN would answer on the app's behalf, below that check,
        // and can answer with its own 404 for a URL that is perfectly valid.
        // Pin the transport so the only egress policy is ours.
        .proxy(java.net.Proxy.NO_PROXY)
        .build()

    /**
     * 0.9.93: strip a stray space and a trailing slash from a URL.
     *
     * The trailing slash is the one mutation that reliably 404s on GitHub's
     * raw CDN: `.../CancellableContinuation.kt` is 200 and
     * `.../CancellableContinuation.kt/` is 404. A URL that is only the
     * origin keeps its slash.
     */
    internal fun normaliseUrl(raw: String): String {
        val trimmed = raw.trim()
        val schemeEnd = trimmed.indexOf("://")
        if (schemeEnd < 0) return trimmed
        val rest = trimmed.substring(schemeEnd + 3)
        val slash = rest.indexOf('/')
        if (slash < 0) return trimmed
        val authority = rest.substring(0, slash)
        var path = rest.substring(slash)
        // Keep the query/fragment: only the path is de-slashed.
        val cut = path.indexOfAny(charArrayOf('?', '#'))
        val query = if (cut >= 0) path.substring(cut) else ""
        if (cut >= 0) path = path.substring(0, cut)
        while (path.length > 1 && path.endsWith("/")) path = path.dropLast(1)
        return trimmed.substring(0, schemeEnd + 3) + authority + path + query
    }

    /**
     * #158: check the host of THIS request before opening a socket, then make
     * the call. Used for the first URL and every redirect hop, so a blocked
     * target is never contacted. [checkHost] throws on refusal.
     */
    private fun executeChecked(request: Request): Response {
        checkHost(request.url.host)
        return client.newCall(request).execute()
    }

    /**
     * Fetches [request] and follows its redirects under the SAME policy the
     * main path uses: every hop is host-checked by [checkHost] BEFORE it is
     * requested, and the chain is capped at [MAX_REDIRECTS].
     *
     * 0.9.96: the GitHub raw fallback NEEDS this. `github.com/<owner>/<repo>/raw/<ref>/<path>`
     * answers 302 to the raw host, so the old single-hop fallback stopped at
     * the redirect, the 302 was not "successful", and the fallback was thrown
     * away — every raw GitHub 404 stayed a 404 and Vorv could not read source
     * from GitHub at all.
     */
    private fun fetchFollowingRedirects(request: Request): Response {
        var req = request
        var hops = 0
        var response = executeChecked(req)
        while (response.isRedirect) {
            val location = response.header("Location")
            response.close()
            if (location.isNullOrBlank()) {
                throw IOException("redirect without a Location header")
            }
            if (hops >= MAX_REDIRECTS) {
                throw IOException("more than $MAX_REDIRECTS redirects")
            }
            val next = req.url.resolve(location)
                ?: throw IOException("unparseable redirect target: $location")
            if (next.scheme != "http" && next.scheme != "https") {
                throw IOException("non-http(s) redirect target: $next")
            }
            req = req.newBuilder().url(next).build()
            hops++
            response = executeChecked(req)
        }
        return response
    }

    /** Streams at most [MAX_BYTES] bytes as UTF-8 text — see the top-level
     *  [readCappedUtf8] (M4) for the byte-true budget and tail trimming. */
    private fun readCapped(stream: java.io.InputStream?, maxBytes: Long): String =
        readCappedUtf8(stream, maxBytes)

    private fun isTextual(contentType: String): Boolean =
        contentType.startsWith("text/") ||
            contentType in setOf(
                "application/json", "application/xml", "application/xhtml+xml",
                "application/javascript", "application/x-yaml", "application/rss+xml",
                "application/atom+xml",
            ) ||
            contentType.endsWith("+xml") || contentType.endsWith("+json")

    /**
     * jsoup-based HTML → text: removes script/style/head, converts block
     * boundaries to newlines via a marker that survives text() whitespace
     * collapsing, then restores them (replaces the old regex approach —
     * audit L-4).
     */
    private fun htmlToText(html: String): String {
        val doc = Jsoup.parse(html)
        doc.select("script,style,noscript,template,head").remove()
        val marker = "⟦NL⟧"
        doc.select("br").append(marker)
        doc.select("p,div,h1,h2,h3,h4,h5,h6,li,tr,blockquote,pre,section,article,header,footer")
            .append(marker + marker)
        val text = doc.body()?.text() ?: doc.text()
        return text
            .replace(marker + marker, "\n\n")
            .replace(marker, "\n")
            .replace(Regex("\n{3,}"), "\n\n")
            .trim()
    }

    private companion object {
        const val MAX_BYTES = 2_000_000L

        /** #158: a redirect chain longer than this is refused, not walked. */
        const val MAX_REDIRECTS = 5

        /** M-2: 8 000 before, same number now — with the honest marker. */
        const val MAX_OUTPUT_CHARS = 8_000
    }
}

/**
 * M4 (code review, 2026-11): streams at most [maxBytes] actual BYTES as
 * UTF-8 text. The previous loop counted decoded CHARS against the byte
 * budget, so multi-byte content (CJK, emoji) pulled up to 4x the nominal
 * cap through the network before stopping. A cap that splits a multi-byte
 * character mid-sequence is trimmed by [trimPartialUtf8Tail] so the text
 * never ends in U+FFFD. Top-level internal + pure so the byte-budget
 * behaviour is unit-testable.
 */
internal fun readCappedUtf8(stream: java.io.InputStream?, maxBytes: Long): String {
    if (stream == null) return ""
    stream.use { s ->
        val bos = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0L
        while (total < maxBytes) {
            val n = s.read(buf, 0, minOf(buf.size.toLong(), maxBytes - total).toInt())
            if (n <= 0) break
            total += n
            bos.write(buf, 0, n)
        }
        val truncated = total >= maxBytes && s.read() != -1
        val decoded = trimPartialUtf8Tail(bos.toByteArray()).toString(Charsets.UTF_8)
        return if (truncated) {
            decoded + "\n…(truncated at $maxBytes bytes)"
        } else decoded
    }
}

/**
 * M4 (code review, 2026-11): drops a trailing INCOMPLETE UTF-8 sequence (a
 * lead byte whose continuation bytes fell past the byte cap) so a capped
 * read never ends mid-character.
 */
internal fun trimPartialUtf8Tail(bytes: ByteArray): ByteArray {
    for (i in 1..minOf(4, bytes.size)) {
        val b = bytes[bytes.size - i].toInt() and 0xFF
        if (b and 0xC0 == 0x80) continue // continuation byte — keep looking left
        val expected = when {
            b and 0xF8 == 0xF0 -> 4
            b and 0xF0 == 0xE0 -> 3
            b and 0xE0 == 0xC0 -> 2
            else -> 1
        }
        // Lead byte present but fewer than `expected` bytes remain →
        // the sequence is incomplete: cut it off entirely.
        return if (i < expected) bytes.copyOf(bytes.size - i) else bytes
    }
    // Degenerate all-continuation tail — leave it; the decoder will do the
    // honest replacement-char thing.
    return bytes
}
