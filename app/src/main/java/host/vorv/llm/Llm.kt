package host.vorv.llm

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import host.vorv.llm.provider.ProviderRegistry
import host.vorv.tools.NetworkGuard
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import host.vorv.tools.Attempt
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * LLM contract. Vorv uses the provider and model chosen in Setup (with native
 * function calling), served from the cloud. The on-device model was removed on
 * 2026-12-25 by the owner's decision, so every engine is cloud-only now.
 */
interface Llm {
    /** Returns either a final answer or a tool call request. */
    suspend fun step(messages: List<Message>, tools: List<ToolSpec>): LlmResponse

    /**
     * Streaming variant: forwards each text delta to [onDelta] while the
     * reply is generated, then returns the same final response as [step].
     * Engines that do not stream keep the default by delegating to [step].
     */
    suspend fun stepStreaming(
        messages: List<Message>,
        tools: List<ToolSpec>,
        onDelta: suspend (String) -> Unit,
    ): LlmResponse = step(messages, tools)

    val label: String

    /**
     * The model's real context window, in tokens: what the provider will
     * accept for prompt AND reply together.
     *
     * This used to be a flat 100 000 for every engine, and it was wrong in
     * two directions at once: it did not know the chosen model's window, and
     * it counted neither the tool schemas nor the reply the request also
     * carries. The phone showed the result: "the prompt budget was 100000
     * tokens with 27 tools rendered" — a budget that had never counted the
     * 27 tools.
     */
    val contextTokenBudget: Int get() = 100_000

    /**
     * The prompt budget for one call, given the tools that call renders.
     *
     * The number returned is the room for the CONVERSATION: the window minus
     * what the request spends on something else.
     *
     * Every engine pays for its tool schemas — a cloud provider renders the
     * schemas into the prompt it tokenises, so they take room from the same
     * window — and every engine needs room for its own reply. The old
     * comment here claimed that cloud engines "neither render nor pay for
     * them", and that claim is what made the phone's tasks die.
     *
     * Engines that know their own window better (a provider that publishes
     * its model's `context_length`, a model with a documented window)
     * override this and subtract their own numbers.
     */
    fun promptBudget(tools: List<ToolSpec>): Int {
        val toolsCost = PromptBudget.toolTokens(tools)
        val room = contextTokenBudget - toolsCost - maxOutputTokens
        return room.coerceAtLeast(MIN_PROMPT_BUDGET)
    }

    /**
     * The smallest conversation budget an engine will accept. Below this the
     * system prompt alone cannot fit, and the engine must say so rather than
     * compact into nothing.
     */
    val MIN_PROMPT_BUDGET: Int get() = 1_024

    /**
     * Load whatever [promptBudget] depends on, before it is asked. A no-op for
     * engines whose budget is fixed.
     */
    suspend fun prepare() {}

    /**
     * Tokens this engine can emit in ONE reply (output ceiling). Anything that
     * asks the model to reproduce a whole file must stay under this or the
     * reply is cut mid-JSON — the healer uses it to refuse up front instead of
     * discovering the truncation through three compile failures.
     */
    val maxOutputTokens: Int get() = 8192

    /**
     * C-2 (code review, 2026-11-20): how long ONE [step] may take before the
     * kernel cancels it. A cloud call is normally over in seconds; the budget
     * leaves room for a slow provider. Cancellation is cooperative, so a user
     * STOP works regardless of this value.
     */
    val callBudgetMs: Long get() = 240_000L

    companion object {
        /**
         * Internal stream marker: a retry after partial text resets the live
         * bubble so two attempts' fragments never appear as one answer.
         */
        const val STREAM_RESET_MARKER: String = "\u0000VORV_STREAM_RESET\u0000"

        /**
         * The window an engine uses when nothing better is known.
         *
         * It is a LAST resort, not a fact: an engine that knows its model's
         * window says so. The old value (100 000) was applied to every cloud
         * model, which was wrong for a 32k model (the request is refused and
         * the task dies) and for a 256k model (history is compacted away for
         * no reason).
         */
        const val DEFAULT_CONTEXT_TOKEN_BUDGET: Int = 100_000
    }

    data class Message(
        val role: String,        // "system" | "user" | "assistant" | "tool"
        val content: String,
        val toolCalls: List<ToolCall> = emptyList(),
        val toolCallId: String? = null,
    )

    data class ToolCall(val id: String, val name: String, val arguments: String)

    data class ToolSpec(
        val name: String,
        val description: String,
        val parameters: JsonObject,
    )

    /** Either finish with text, or request a tool call. */
    sealed class LlmResponse {
        data class Text(val content: String, val done: Boolean) : LlmResponse()
        /**
         * [truncated] is set when this call was recovered from output that was
         * cut mid-JSON (the engine ran out of output tokens). The arguments are
         * then INCOMPLETE by construction — the kernel refuses to dispatch such
         * a call and tells the model to redo it in pieces, instead of letting a
         * half-written `file_write` report success over a partial file.
         */
        data class ToolUse(
            val toolCalls: List<ToolCall>,
            val reasoning: String?,
            val truncated: Boolean = false,
        ) : LlmResponse()
    }
}

/**
 * #91: an HTTP 200 whose body is not a completion object (a non-array
 * `choices`, no assistant `message`, a `tool_call` with no `function`) is a
 * DETERMINISTIC failure. The same request can only produce the same reply, so
 * it is rethrown immediately instead of being billed three more times by the
 * generic retry.
 */
class NonRetryableLlmException(message: String) : RuntimeException(message)

/**
 * The engine refused the prompt as too long even after the local fitter
 * shortened tools, trimmed history and capped the reply to the room left.
 * Typed so the kernel and the local→online fallback recognise it without
 * depending on the exact wording of a sentence.
 */
class PromptTooLargeException(message: String) : RuntimeException(message)

/**
 * The provider refused the request because it did not fit the model's context
 * window, and it NAMED the window.
 *
 * This is not the same failure as a malformed request: the door answered, the
 * key worked, the model ran — the request was simply larger than the model
 * can hold. Two things follow from that, and the old code did neither:
 *
 *  - the provider must NOT be rested (the door is healthy), and
 *  - the request can be made to fit, because the provider said how big it is
 *    allowed to be. That number is [limit].
 *
 * vLLM (the engine NVIDIA serves) answers such a request with the real
 * figures: "This model's maximum context length is 262144 tokens. However, you
 * requested 300000 tokens (40000 in the messages, 260000 in the completion).
 * Please reduce the length of the messages."
 */
class ContextWindowExceededException(
    code: Int,
    bodyText: String,
    val limit: ContextLimit,
) : LlmHttpException(code, bodyText) {

    override val contextLimit: ContextLimit? get() = limit
}

/**
 * True when a failure means the prompt does not fit the engine's context:
 * GenieX's "Input prompt too long", the app's own no-room refusal, or the
 * earlier wording. Used by the kernel and FallbackLlm to switch to an online
 * provider or to explain plainly what the user can do.
 */
fun Throwable.isPromptTooLargeError(): Boolean {
    if (this is PromptTooLargeException) return true
    val m = message?.lowercase() ?: return false
    return m.contains("input prompt too long") ||
        m.contains("prompt too long") ||
        m.contains("context length exceeded") ||
        m.contains("could not take") && m.contains("prompt tokens") ||
        m.contains("prompt is about") && m.contains("no room to answer") ||
        // NVIDIA/vLLM and OpenAI wording for the same refusal. The old list
        // did not know it, so a request that was too big for the served
        // window came back as an ordinary HTTP error and the task died
        // instead of being shrunk and retried.
        m.contains("maximum context length") ||
        m.contains("context_length_exceeded") ||
        m.contains("exceeds the context") ||
        m.contains("exceed the context") ||
        m.contains("reduce the length of the messages") ||
        m.contains("reduce the length of the prompt") ||
        m.contains("too many tokens") ||
        m.contains("maximum tokens")
}

/**
 * #97: the model was reached (HTTP 200, the key worked) but produced no usable
 * reply. This is a MODEL fault, not a key or network fault — [ModelRescue]
 * reads the type instead of matching the wording of a sentence, which a copy
 * edit used to disable without any test noticing.
 */
open class ModelReplyException(message: String) : RuntimeException(message)

/**
 * HTTP 200 with finish_reason=length before the model wrote any visible text.
 * This is an output-token limit, not a dead provider or a bad key: the kernel
 * can tell the model to split the work and continue instead of ending the task.
 */
class OutputTruncatedException(message: String) : ModelReplyException(message)

/**
 * A failure that came back from the provider with an HTTP status, so callers can tell
 * "the servers are busy" (429, 5xx — worth trying another model) from "this
 * key or request is wrong" (401/403/400 — trying another model is pointless).
 * The message keeps the historical "LLM HTTP <code>: ..." shape because
 * [FallbackLlm.isAuthError] and the episode log already read it.
 */
open class LlmHttpException(val code: Int, private val bodyText: String) :
    RuntimeException("LLM HTTP $code: $bodyText") {
    val overloaded: Boolean get() = code == 429 || code >= 500

    /**
     * The window the PROVIDER said it accepts, when it refused the request
     * for being too long and named the number.
     *
     * vLLM (the engine NVIDIA serves) answers such a request with the real
     * figures — "This model's maximum context length is 262144 tokens. However,
     * you requested 300000 tokens … Please reduce the length of the messages."
     * — and those figures are the only honest source of the window: the app
     * guessed before, and a guess that is too big kills the task on iteration
     * one. Null means the provider named no number, and the app must not
     * invent one.
     */
    open val contextLimit: ContextLimit? get() = ContextLimit.parse(bodyText)

    /**
     * The account cannot use this model at all — no credit, no quota, overdue
     * balance. Retrying is pointless and so is pretending it is a busy server:
     * a free-tier account hitting a paid model lands here, and the answer is
     * "use the free model", not "try again".
     */
    val notEntitled: Boolean
        get() {
            if (code == 402) return true
            val b = bodyText.lowercase()
            return listOf("insufficient", "no quota", "quota exceeded", "arrears", "balance", "billing")
                .any { b.contains(it) }
        }

    /**
     * The provider does not have this model id (retired or renamed). The next id
     * in the chain is a genuine second chance: one stale id used to end the whole
     * chain with "HTTP 404" while a working model sat behind it.
     */
    val unknownModel: Boolean
        get() = code == 404 || (code == 400 && bodyText.lowercase().contains("model"))

    /**
     * Order 8: the provider's own service could not run the request — a
     * degraded model function, a retired model (410), a request timeout — as
     * opposed to the owner's message being malformed. NVIDIA's real 400
     * "DEGRADED function cannot be invoked" lands here. A content problem
     * names the messages/schema and is still rethrown for every provider.
     */
    val providerFault: Boolean
        get() {
            if (code == 404 || code == 408 || code == 410 || code == 425) return true
            if (code != 400 && code != 422) return false
            val b = bodyText.lowercase()
            val contentProblem = listOf(
                "messages[", "messages.", "role is invalid", "invalid role",
                "invalid request", "malformed", "schema", "missing required",
                "context length", "maximum context", "too many tokens",
            ).any { b.contains(it) }
            return !contentProblem
        }

    /** The provider's own words, without the JSON wrapper when there is one. */
    val plainDetail: String
        get() {
            val obj = Attempt.of("parsing the provider error body") {
                JsonParser.parseString(bodyText)
            } as? JsonObject
            val direct = obj?.get("detail")?.takeIf { it.isJsonPrimitive }?.asString
                ?: (obj?.get("error") as? JsonObject)?.get("message")
                    ?.takeIf { it.isJsonPrimitive }?.asString
                ?: obj?.get("error")?.takeIf { it.isJsonPrimitive }?.asString
                ?: obj?.get("message")?.takeIf { it.isJsonPrimitive }?.asString
            return (direct ?: bodyText).trim().replace(Regex("\\s+"), " ").take(180)
        }
}

/**
 * Cloud LLM for any provider that speaks the OpenAI chat format. Native
 * function calling. Throws if apiKey is blank — caller must check first.
 *
 * The address and the model id have no defaults (0.9.30): a blank id must
 * never build a request for "", so [BrainTarget] resolves them and this class
 * refuses a blank one outright.
 *
 * v0.6.0 hardening (audit findings M-2, M-3, M-4):
 *  - retry backoff uses non-blocking delay(), not Thread.sleep
 *  - total retry budget is bounded and reported honestly
 *  - defensive handling of an empty "choices" array
 *  - one shared OkHttpClient (connection pool reuse) with private-network
 *    egress blocked via NetworkGuard.PublicDns
 */
class CloudLlm(
    private val apiKey: String,
    private val baseUrl: String,
    val modelName: String,
    client: OkHttpClient? = null,
    private val maxAttempts: Int = MAX_ATTEMPTS,
    private val backoffMs: Long = 1_500L,
    private val provider: host.vorv.llm.provider.Provider? = null,
    /**
     * C-2 (code review, 2026-11-20): the whole [step] — every attempt, every
     * backoff — shares one wall-clock budget. Before this, one call could sit
     * in a blocking read for up to 150 s and the retry loop could spend that
     * four times over, while the kernel had no timeout around it at all: a
     * stopped task kept its spinner, and STOP only took effect when the
     * blocking read happened to return.
     */
    private val requestBudgetMs: Long = REQUEST_BUDGET_MS,
    /**
     * The reply ceiling this route asks for. 8,192 tokens is the app-build size:
     * a whole Kotlin screen file in one answer instead of four fragments. The
     * owner's NVIDIA key serves a 1M-context model, and the free tier is not
     * billed per token, so a larger reply costs nothing. A route that refuses
     * 8,192 is reported by the HTTP error and the caller falls back to
     * [SMALL_OUTPUT_TOKENS].
     */
    private val replyTokens: Int = MAX_OUTPUT_TOKENS,
    /**
     * This model's real context window, in tokens, when the app knows it.
     *
     * The flat 100 000 the interface defaults to was wrong for every cloud
     * model: too big for a model that serves 32k (the request is refused and
     * the task dies) and too small for one that serves 256k (the app compacts
     * history it did not need to). The window comes from the provider's own
     * model list when it publishes one, and from the vendor's docs otherwise —
     * see [host.vorv.llm.provider.ModelWindows].
     */
    private val contextWindow: Int? = null,
) : Llm {

    init {
        require(modelName.isNotBlank()) {
            "This provider needs a model name — Setup → Refresh list, then pick one."
        }
    }
    private val model: String get() = modelName

    /**
     * The concrete model the provider says served the last reply. A router
     * alias (`openrouter/free`) answers with the id it actually picked, so the
     * header names that id instead of the alias the owner typed.
     */
    @Volatile
    var answeredModel: String? = null
        private set

    override val label: String
        get() = "${answeredModel ?: model} (cloud)"

    /** The true reply ceiling for this route, so every message names it. */
    override val maxOutputTokens: Int get() = replyTokens

    /**
     * This route's real context window.
     *
     * The window comes from the provider's OWN model list when it publishes
     * one (`context_length`), from the vendor's documented window for the
     * models Vorv ships with, and only then from the flat default. A window
     * that is too big is not a safe default: the request is refused and the
     * task dies at iteration 1, which is exactly what the phone showed.
     */
    override val contextTokenBudget: Int
        get() = contextWindow
            ?: host.vorv.llm.provider.ModelWindows.windowFor(model)
            ?: Llm.DEFAULT_CONTEXT_TOKEN_BUDGET

    // H-5: whatever client a caller injects, a prompt is never re-sent to a
    // redirect target — so the policy is applied to the instance we use.
    private val client: OkHttpClient = (client ?: Companion.client).newBuilder()
        .followRedirects(false)
        .build()

    /** A real keyless door (Kilo anonymous free models) has no key to require. */
    private fun keyAllowed(): Boolean = apiKey.isNotBlank() || provider?.needsKey == false

    override suspend fun step(messages: List<Llm.Message>, tools: List<Llm.ToolSpec>): Llm.LlmResponse =
        withContext(Dispatchers.IO) {
            require(keyAllowed()) { "$model requires an API key — add one in Setup tab." }
            answeredModel = null
            // L-6: a key that cannot be sent is a deterministic failure. Say it
            // once, here, instead of retrying it four times and reporting that
            // "the call failed after 4 attempts".
            host.vorv.llm.provider.ApiKey.normalize(apiKey)
            // H-5: a cleartext provider address never gets a prompt, even if
            // it was stored before this check existed.
            host.vorv.llm.provider.ProviderUrl.rejectionReason(baseUrl)?.let {
                throw IllegalArgumentException(it)
            }

            fun buildBody(withTools: Boolean): String = JsonObject().apply {
                addProperty("model", model)
                addProperty("temperature", 0.4)
                addProperty("max_tokens", replyTokens)
                add("messages", com.google.gson.JsonArray().apply {
                    messages.forEach { m ->
                        add(JsonObject().apply {
                            addProperty("role", m.role)
                            addProperty("content", m.content)
                            if (m.toolCalls.isNotEmpty()) {
                                add("tool_calls", com.google.gson.JsonArray().apply {
                                    m.toolCalls.forEach { tc ->
                                        add(JsonObject().apply {
                                            addProperty("id", tc.id)
                                            addProperty("type", "function")
                                            add("function", JsonObject().apply {
                                                addProperty("name", tc.name)
                                                addProperty("arguments", tc.arguments)
                                            })
                                        })
                                    }
                                })
                            }
                            m.toolCallId?.let { addProperty("tool_call_id", it) }
                        })
                    }
                })
                if (withTools && tools.isNotEmpty()) {
                    add("tools", com.google.gson.JsonArray().apply {
                        tools.forEach { spec ->
                            add(JsonObject().apply {
                                addProperty("type", "function")
                                add("function", JsonObject().apply {
                                    addProperty("name", spec.name)
                                    addProperty("description", spec.description)
                                    add("parameters", spec.parameters)
                                })
                            })
                        }
                    })
                    nvidiaToolKwargs(model)?.let { add("chat_template_kwargs", it) }
                }
            }.toString()

            val bodyWithTools = buildBody(true)
            val bodyNoTools = buildBody(false)
            // 0.9.18 — a provider (or a gateway in front of one) that rejects
            // tool schemas with 400 must still be usable: retry once as a plain
            // chat, and remember it for the rest of the task.
            var includeTools = tools.isNotEmpty()

            var lastErr: String? = null
            var lastCode = 0
            val url = ProviderRegistry.chatCompletionsUrl(baseUrl)
            // C-2: the deadline is shared by every attempt, so a hanging
            // provider costs one budget, not maxAttempts x one read timeout.
            val deadline = System.currentTimeMillis() + requestBudgetMs
            for (attempt in 0 until maxAttempts) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0) break
                try {
                    val payload = if (includeTools) bodyWithTools else bodyNoTools
                    val req = host.vorv.llm.provider.BrainHttp
                        .applyAuth(Request.Builder().url(url), provider, apiKey)
                        .addHeader("Accept-Language", "en-US,en")
                        .addHeader("Content-Type", "application/json")
                        .post(payload.toRequestBody("application/json".toMediaType()))
                        .build()

                    // M-1 (code review, 2026-11): read a ceiling, not the
                    // whole stream — a huge or endless body used to be
                    // buffered in full (OOM). C-2: the exchange is async and
                    // cancellable, so STOP or the deadline cancels the OkHttp
                    // Call itself, and a blocking read cannot outlive the task.
                    val call = client.newCall(req)
                    withTimeout(remaining) { call.awaitResponse() }.use { res ->
                        val responseBody = readBounded(res.body)
                        // Redacted truth for Brain health: the address, the
                        // model, THAT a key was sent (never which), the code
                        // and the body head. A 401 then names its own cause
                        // instead of being guessed at in a screenshot.
                        BrainState.recordExchange(
                            BrainFacts.Exchange(
                                url = url,
                                model = model,
                                authorizationSent = apiKey.isNotBlank(),
                                code = res.code,
                                // 0.9.51: health reads a completion object, not
                                // the raw body cut at 600 chars. A long reply
                                // used to be cut mid-JSON, so every good answer
                                // looked like "HTTP 200 with no text" and the
                                // next send was refused as a retired model.
                                body = if (res.isSuccessful) {
                                    normalizeCompletionBody(responseBody)
                                } else {
                                    responseBody.take(600)
                                },
                                toolsSent = includeTools,
                            ),
                        )
                        if (res.code == 429 || res.code >= 500) {
                            lastCode = res.code
                            lastErr = "HTTP ${res.code}: ${responseBody.take(200)}"
                            if (attempt < maxAttempts - 1) {
                                // Non-blocking backoff (was Thread.sleep — audit M-2).
                                delay(backoffMs * (1L shl attempt) + (Math.random() * 500).toLong())
                            }
                            return@use
                        }
                        if (res.code in 300..399) {
                            // H-5: with redirects off, a 3xx is where the old
                            // client would have followed to another host and
                            // re-sent the prompt (and the key) there.
                            val location = res.header("Location") ?: "(no Location header)"
                            lastErr = "provider redirected the request to $location — redirects are refused"
                            throw LlmHttpException(res.code, lastErr)
                        }
                        if (!res.isSuccessful) {
                            val b = responseBody.lowercase()
                            if (res.code == 400 && includeTools &&
                                (b.contains("tool") || b.contains("function")) &&
                                !b.contains("degraded") && !b.contains("cannot be invoked")
                            ) {
                                // The tools schema itself was refused. That is not
                                // a broken key and not a busy provider — it is an
                                // incompatibility one retry can settle.
                                includeTools = false
                                lastCode = res.code
                                lastErr = "provider refused tool calling (HTTP 400); asking without tools"
                                return@use
                            }
                            // 0.9.90: the provider refused the request because
                            // it did not fit the model's context window, and it
                            // NAMED the window ("This model's maximum context
                            // length is 262144 tokens. However, you requested
                            // 300000 tokens … Please reduce the length of the
                            // messages."). That number is the only honest
                            // source of the window, so it is carried in a
                            // typed failure: the kernel shrinks the request to
                            // fit and retries, and the chain does NOT put a
                            // healthy door to rest because one request was
                            // too big for one model.
                            ContextLimit.parse(responseBody)?.let { limit ->
                                throw ContextWindowExceededException(res.code, responseBody, limit)
                            }
                            // L-5 (code review, 2026-11): every other 4xx
                            // (400 bad request, 401/403 bad key, 404 wrong
                            // model, …) is DETERMINISTIC — the same request
                            // will fail identically. The old generic catch
                            // retried them for up to 4 attempts / ~10 s of
                            // dead air and burned quota for nothing. These
                            // now fail fast via [NonRetryableLlmException].
                            throw LlmHttpException(res.code, responseBody.take(300))
                        }
                        val json = try {
                            JsonParser.parseString(responseBody).asJsonObject
                        } catch (e: Exception) {
                            // Name the real cause: a bare "Expected BEGIN_OBJECT"
                            // told nobody which provider or how big it was.
                            throw NonRetryableLlmException(
                                "LLM reply was not a completion object (HTTP ${res.code}, " +
                                    "${responseBody.length} chars read): it is not valid JSON. Nothing was run.",
                            )
                        }

                        // A router alias reports the model it picked here. Keep
                        // it so the header names the model that actually spoke.
                        json.get("model")?.takeIf { it.isJsonPrimitive }?.asString
                            ?.trim()?.takeIf { it.isNotBlank() }?.let { answeredModel = it }

                        // Defensive: some error shapes return an empty choices array (audit M-4).
                        // #91: a missing/non-array/empty choices field cannot
                        // change on a retry, so it fails fast.
                        val choicesEl = json.get("choices")
                        if (choicesEl == null || !choicesEl.isJsonArray || choicesEl.asJsonArray.size() == 0) {
                            throw NonRetryableLlmException("LLM returned no choices: ${responseBody.take(300)}")
                        }
                        val choices = choicesEl.asJsonArray
                        val choice = choices[0].asJsonObject
                        val finish = choice.get("finish_reason")?.takeIf { !it.isJsonNull }?.asString ?: "stop"
                        // 2026-11-23: a reply without a "message" object was an
                        // NPE here, dressed up by the kernel as an engine fault.
                        val msg = choice.getAsJsonObject("message")
                            ?: throw NonRetryableLlmException(
                                "HTTP ${res.code} without an assistant message " +
                                    "(finish_reason=$finish): ${responseBody.take(240)}",
                            )
                        // A gateway may send content as an array of parts, or
                        // put the reply text in reasoning/reasoning_content/
                        // reasoning_details. Reading only message.content made
                        // a real answer look empty (and retried four times).
                        val rawContent = CompletionText.content(msg)
                        val content = rawContent.ifBlank { CompletionText.reasoning(msg) }
                        val toolCallsEl = msg.get("tool_calls")
                        if (toolCallsEl != null && !toolCallsEl.isJsonNull && !toolCallsEl.isJsonArray) {
                            throw NonRetryableLlmException(
                                "HTTP ${res.code} reply has a non-array tool_calls field: ${responseBody.take(240)}",
                            )
                        }
                        val toolCallsArr = toolCallsEl?.takeIf { it.isJsonArray }?.asJsonArray
                        if (finish == "length" && rawContent.isBlank() &&
                            (toolCallsArr == null || toolCallsArr.size() == 0)
                        ) {
                            throw OutputTruncatedException(
                                "HTTP ${res.code}, but model \"$model\" hit the $replyTokens-token output " +
                                    "ceiling before saying anything (${CompletionText.emptyReplyReason(responseBody)}).",
                            )
                        }
                        if (content.isBlank() && (toolCallsArr == null || toolCallsArr.size() == 0)) {
                            // Never hand the kernel an empty answer as if it
                            // were one: name what the provider did. A blank
                            // bubble reads as "the agent is broken".
                            throw ModelReplyException(
                                "HTTP ${res.code}, but model \"$model\" returned no text: the provider sent " +
                                    "an empty message (${CompletionText.emptyReplyReason(responseBody)}).",
                            )
                        }

                        return@withContext if (toolCallsArr != null && toolCallsArr.size() > 0) {
                            val calls = try {
                                toolCallsArr.map { tcEl ->
                                    val tc = tcEl.asJsonObject
                                    val fn = tc.getAsJsonObject("function")
                                        ?: throw NonRetryableLlmException("tool_call has no function object")
                                    Llm.ToolCall(
                                        id = tc.get("id")?.takeIf { !it.isJsonNull }?.asString
                                            ?: java.util.UUID.randomUUID().toString(),
                                        name = fn.get("name").asString,
                                        arguments = fn.get("arguments")?.takeIf { !it.isJsonNull }?.asString ?: "{}",
                                    )
                                }
                            } catch (e: NonRetryableLlmException) {
                                throw e
                            } catch (e: Exception) {
                                throw NonRetryableLlmException(
                                    "HTTP ${res.code} reply had a malformed tool call: ${responseBody.take(240)}",
                                )
                            }
                            Llm.LlmResponse.ToolUse(
                                calls,
                                reasoning = content.takeIf { it.isNotBlank() },
                                truncated = finish == "length",
                            )
                        } else {
                            // A gateway may hand the model's own template markup
                            // through as content instead of parsed tool_calls
                            // (Qwen coder models do). That is a call, not an
                            // answer: chat used to print the tags verbatim under
                            // "[uncited] — no tool evidence" and the task stalled.
                            if (!content.contains("<tool_call>")) {
                                Llm.LlmResponse.Text(content, done = finish == "stop")
                            } else {
                                val leaked = ToolCallParser.parse(content, tools.map { it.name }.toSet())
                                if (leaked is Llm.LlmResponse.ToolUse) {
                                    leaked
                                } else {
                                    // A-166: markup the parser cannot turn into a
                                    // call (no <function=…>, or cut off before it)
                                    // used to come back as Text, tags and all, and
                                    // chat printed it as an uncited answer. A named
                                    // failure is honest; the kernel can report it.
                                    throw NonRetryableLlmException(
                                        "provider returned tool-call markup that could not be " +
                                            "parsed (${content.length} chars, no call extracted); " +
                                            "refusing to show it as an answer",
                                    )
                                }
                            }
                        }
                    }
                } catch (e: TimeoutCancellationException) {
                    // Our own deadline, not the caller's cancellation: this is
                    // a failed attempt, and the message says what happened.
                    lastErr = "$model did not answer within ${requestBudgetMs / 1000}s"
                    if (attempt < maxAttempts - 1) {
                        val left = deadline - System.currentTimeMillis()
                        if (left > 0) delay(kotlin.math.min(backoffMs * (1L shl attempt), left))
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    // N-L1 (VRA-2026-1103): cancellation is not a retryable
                    // failure — the task was timed out or cancelled. Retrying
                    // it would keep a dead task's worker busy for up to
                    // MAX_ATTEMPTS more calls in the background.
                    throw e
                } catch (e: LlmHttpException) {
                    // L-5: deterministic client-side failures fail FAST —
                    // same request, same answer, no retry theater.
                    throw e
                } catch (e: NonRetryableLlmException) {
                    // #91: a malformed 200 is equally deterministic.
                    throw e
                } catch (e: OutputTruncatedException) {
                    // Keep the typed output-limit failure so the kernel can
                    // tell the model to split the work instead of stopping.
                    throw e
                } catch (e: Exception) {
                    lastErr = e.message
                    if (attempt < maxAttempts - 1) {
                        delay(backoffMs * (1L shl attempt))
                    }
                }
            }
            throw if (lastCode != 0) {
                LlmHttpException(lastCode, "after $maxAttempts attempts: $lastErr")
            } else {
                RuntimeException("LLM call failed after $maxAttempts attempts: $lastErr")
            }
        }

    /**
     * 0.9.49 streaming: ask the provider for SSE (`stream: true`), forward
     * content deltas while they arrive, and return the same [LlmResponse] as
     * [step]. Non-SSE replies still parse through [parseStreamFallback], so a
     * gateway that ignores `stream` keeps working.
     */
    override suspend fun stepStreaming(
        messages: List<Llm.Message>,
        tools: List<Llm.ToolSpec>,
        onDelta: suspend (String) -> Unit,
    ): Llm.LlmResponse = withContext(Dispatchers.IO) {
        require(keyAllowed()) { "$model requires an API key — add one in Setup tab." }
        answeredModel = null
        host.vorv.llm.provider.ApiKey.normalize(apiKey)
        host.vorv.llm.provider.ProviderUrl.rejectionReason(baseUrl)?.let {
            throw IllegalArgumentException(it)
        }

        fun buildBody(withTools: Boolean): String = JsonObject().apply {
            addProperty("model", model)
            addProperty("temperature", 0.4)
            addProperty("max_tokens", replyTokens)
            addProperty("stream", true)
            add("messages", com.google.gson.JsonArray().apply {
                messages.forEach { m ->
                    add(JsonObject().apply {
                        addProperty("role", m.role)
                        addProperty("content", m.content)
                        if (m.toolCalls.isNotEmpty()) {
                            add("tool_calls", com.google.gson.JsonArray().apply {
                                m.toolCalls.forEach { tc ->
                                    add(JsonObject().apply {
                                        addProperty("id", tc.id)
                                        addProperty("type", "function")
                                        add("function", JsonObject().apply {
                                            addProperty("name", tc.name)
                                            addProperty("arguments", tc.arguments)
                                        })
                                    })
                                }
                            })
                        }
                        m.toolCallId?.let { addProperty("tool_call_id", it) }
                    })
                }
            })
            if (withTools && tools.isNotEmpty()) {
                add("tools", com.google.gson.JsonArray().apply {
                    tools.forEach { spec ->
                        add(JsonObject().apply {
                            addProperty("type", "function")
                            add("function", JsonObject().apply {
                                addProperty("name", spec.name)
                                addProperty("description", spec.description)
                                add("parameters", spec.parameters)
                            })
                        })
                    }
                })
                nvidiaToolKwargs(model)?.let { add("chat_template_kwargs", it) }
            }
        }.toString()

        val bodyWithTools = buildBody(true)
        val bodyNoTools = buildBody(false)
        var includeTools = tools.isNotEmpty()
        val url = ProviderRegistry.chatCompletionsUrl(baseUrl)
        val deadline = System.currentTimeMillis() + requestBudgetMs
        var lastErr: String? = null
        var lastCode = 0
        var sawHttpOk = false

        suspend fun resetLiveIfPartial(partial: Boolean) {
            if (partial) onDelta(Llm.STREAM_RESET_MARKER)
        }

        for (attempt in 0 until maxAttempts) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) break
            var retryDelay = false
            var streamedThisAttempt = false
            val attemptDelta: suspend (String) -> Unit = { text ->
                if (text.isNotEmpty()) {
                    streamedThisAttempt = true
                    onDelta(text)
                }
            }
            try {
                val payload = if (includeTools) bodyWithTools else bodyNoTools
                val req = host.vorv.llm.provider.BrainHttp
                    .applyAuth(Request.Builder().url(url), provider, apiKey)
                    .addHeader("Accept-Language", "en-US,en")
                    .addHeader("Accept", "text/event-stream")
                    .addHeader("Content-Type", "application/json")
                    .post(payload.toRequestBody("application/json".toMediaType()))
                    .build()
                val call = client.newCall(req)
                val currentRes = AtomicReference<Response?>(null)
                val result: Llm.LlmResponse? = withTimeout(remaining) {
                    // STOP must close the socket at once, not after the next
                    // line arrives. A child waiting for cancellation runs its
                    // finally block as soon as the job is cancelled, closing
                    // both the Call and the open Response.
                    val done = AtomicBoolean(false)
                    val cancelWatcher = launch(start = CoroutineStart.UNDISPATCHED) {
                        try {
                            awaitCancellation()
                        } finally {
                            if (!done.get()) {
                                Attempt.of("close the stream on STOP") {
                                    // Cancel first: closing a chunked body can try
                                    // to drain it, which blocks on a stalled server.
                                    call.cancel()
                                    currentRes.get()?.close()
                                }
                            }
                        }
                    }
                    try {
                        call.awaitResponse().use { res ->
                            currentRes.set(res)
                            val contentType = res.header("Content-Type")?.lowercase().orEmpty()
                            val isSse = contentType.contains("text/event-stream")
                            if (!res.isSuccessful) {
                                val body = readBounded(res.body)
                                BrainState.recordExchange(
                                    BrainFacts.Exchange(
                                        url = url,
                                        model = model,
                                        authorizationSent = apiKey.isNotBlank(),
                                        code = res.code,
                                        body = body.take(600),
                                        toolsSent = includeTools,
                                    ),
                                )
                                if (res.code == 429 || res.code >= 500) {
                                    lastCode = res.code
                                    lastErr = "HTTP ${res.code}: ${body.take(200)}"
                                    retryDelay = true
                                    null
                                } else if (res.code in 300..399) {
                                    val location = res.header("Location") ?: "(no Location header)"
                                    lastErr = "provider redirected the request to $location — redirects are refused"
                                    throw LlmHttpException(res.code, lastErr ?: "redirects are refused")
                                } else {
                                    val b = body.lowercase()
                                    if (res.code == 400 && includeTools &&
                                        (b.contains("tool") || b.contains("function")) &&
                                        !b.contains("degraded") && !b.contains("cannot be invoked")
                                    ) {
                                        includeTools = false
                                        lastCode = res.code
                                        lastErr = "provider refused tool calling (HTTP 400); asking without tools"
                                        null
                                    } else {
                                        // 0.9.90: same typed context-limit
                                        // refusal as the non-streaming path:
                                        // the provider named the window it
                                        // accepts, so the request can be
                                        // shrunk to fit instead of killing
                                        // the task.
                                        ContextLimit.parse(body)?.let { limit ->
                                            throw ContextWindowExceededException(res.code, body, limit)
                                        }
                                        throw LlmHttpException(res.code, body.take(300))
                                    }
                                }
                            } else {
                                sawHttpOk = true
                                val response = if (isSse) {
                                    readStreamResponse(res, tools, attemptDelta)
                                } else {
                                    val body = readBounded(res.body)
                                    parseStreamFallback(res.code, body, tools).also { parsed ->
                                        if (parsed is Llm.LlmResponse.Text && parsed.content.isNotBlank()) {
                                            attemptDelta(parsed.content)
                                        }
                                    }
                                }
                                // 0.9.51: record a real completion object. The
                                // old code stored the answer text (or just the
                                // tool names), which is not JSON; BrainFacts
                                // then read answered=false and BrainChoice
                                // refused the next send as "probably retired".
                                BrainState.recordExchange(
                                    BrainFacts.Exchange(
                                        url = url,
                                        model = model,
                                        authorizationSent = apiKey.isNotBlank(),
                                        code = res.code,
                                        body = healthBody(response),
                                        toolsSent = includeTools,
                                    ),
                                )
                                response
                            }
                        }
                    } finally {
                        done.set(true)
                        cancelWatcher.cancel()
                    }
                }
                if (result != null) return@withContext result
                if (retryDelay && attempt < maxAttempts - 1) {
                    delay(backoffMs * (1L shl attempt) + (Math.random() * 500).toLong())
                }
            } catch (e: TimeoutCancellationException) {
                lastErr = "$model did not answer within ${requestBudgetMs / 1000}s"
                if (attempt < maxAttempts - 1) {
                    resetLiveIfPartial(streamedThisAttempt)
                    streamedThisAttempt = false
                    val left = deadline - System.currentTimeMillis()
                    if (left > 0) delay(kotlin.math.min(backoffMs * (1L shl attempt), left))
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: LlmHttpException) {
                throw e
            } catch (e: NonRetryableLlmException) {
                throw e
            } catch (e: ModelReplyException) {
                throw e
            } catch (e: Exception) {
                // A closed socket on STOP arrives as IOException: never turn
                // user cancellation into a retry or a final error sentence.
                currentCoroutineContext().ensureActive()
                lastErr = e.message ?: e.javaClass.simpleName
                if (attempt < maxAttempts - 1) {
                    resetLiveIfPartial(streamedThisAttempt)
                    streamedThisAttempt = false
                    delay(backoffMs * (1L shl attempt))
                }
            }
        }
        throw if (lastCode != 0) {
            LlmHttpException(lastCode, "after $maxAttempts attempts: $lastErr")
        } else if (sawHttpOk) {
            NonRetryableLlmException(
                "The provider answered HTTP 200, but the reply could not be completed: " +
                    "$lastErr. Nothing was run.",
            )
        } else {
            RuntimeException("LLM call failed after $maxAttempts attempts: $lastErr")
        }
    }

    private class StreamedToolCall {
        var id: String = ""
        val name = StringBuilder()
        val arguments = StringBuilder()
    }

    /** Reads OpenAI-style `data: {...}` lines, emitting content as it arrives. */
    private suspend fun readStreamResponse(
        res: Response,
        tools: List<Llm.ToolSpec>,
        onDelta: suspend (String) -> Unit,
    ): Llm.LlmResponse {
        val content = StringBuilder()
        val reasoning = StringBuilder()
        val calls = sortedMapOf<Int, StreamedToolCall>()
        var finishReason: String? = null
        var sawDone = false
        var sawFinish = false
        var total = 0

        fun account(added: Int) {
            total += added
            if (total > MAX_RESPONSE_CHARS) {
                throw NonRetryableLlmException(
                    "the streamed reply exceeded $MAX_RESPONSE_CHARS chars; refusing to keep it in memory",
                )
            }
        }

        val source = res.body?.source()
            ?: throw NonRetryableLlmException("Provider stream had no response body")
        // STOP cancellation is handled by the watcher in stepStreaming,
        // which closes this Response and cancels the Call immediately.
        source.use { src ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val line = (src.readUtf8Line() ?: break).trimEnd('\r')
                if (line.isBlank() || line.startsWith(":") || !line.startsWith("data:")) continue
                val payload = line.removePrefix("data:").trim()
                if (payload == "[DONE]") {
                    sawDone = true
                    break
                }
                if (payload.isEmpty()) continue
                val obj = try {
                    JsonParser.parseString(payload).asJsonObject
                } catch (e: Exception) {
                    throw NonRetryableLlmException(
                        "Provider stream sent a malformed event: ${payload.take(160)}",
                    )
                }
                obj.get("model")?.takeIf { it.isJsonPrimitive }?.asString
                    ?.trim()?.takeIf { it.isNotBlank() }?.let { answeredModel = it }
                val errorEl = obj.get("error")
                if (errorEl != null && !errorEl.isJsonNull) {
                    val msg = (errorEl as? JsonObject)?.get("message")
                        ?.takeIf { it.isJsonPrimitive }?.asString
                        ?: errorEl.toString()
                    throw RuntimeException("Provider stream error: ${msg.take(300)}")
                }
                val choices = obj.get("choices")
                if (choices == null || !choices.isJsonArray || choices.asJsonArray.size() == 0) continue
                val choice = choices.asJsonArray[0] as? JsonObject ?: continue
                choice.get("finish_reason")?.takeIf { it.isJsonPrimitive && !it.isJsonNull }?.asString?.let {
                    finishReason = it
                    sawFinish = true
                }
                val delta = (choice.get("delta") as? JsonObject)
                    ?: (choice.get("message") as? JsonObject)
                    ?: continue
                val text = CompletionText.content(delta)
                if (text.isNotEmpty()) {
                    account(text.length)
                    content.append(text)
                    onDelta(text)
                }
                val thought = CompletionText.reasoning(delta)
                if (thought.isNotEmpty()) {
                    account(thought.length)
                    reasoning.append(thought)
                }
                val toolCallsEl = delta.get("tool_calls")
                if (toolCallsEl != null && toolCallsEl.isJsonArray) {
                    toolCallsEl.asJsonArray.forEachIndexed { pos, el ->
                        val tco = el as? JsonObject ?: return@forEachIndexed
                        val idx = tco.get("index")?.takeIf { it.isJsonPrimitive }?.asInt ?: pos
                        val acc = calls.getOrPut(idx) { StreamedToolCall() }
                        tco.get("id")?.takeIf { it.isJsonPrimitive }?.asString
                            ?.takeIf { it.isNotBlank() }?.let { acc.id = it }
                        val fn = tco.getAsJsonObject("function") ?: return@forEachIndexed
                        fn.get("name")?.takeIf { it.isJsonPrimitive }?.asString
                            ?.takeIf { it.isNotEmpty() && it != acc.name.toString() }
                            ?.let { acc.name.append(it) }
                        fn.get("arguments")?.let { argEl ->
                            val arg = when {
                                argEl.isJsonNull -> ""
                                argEl.isJsonPrimitive -> argEl.asString
                                argEl.isJsonObject || argEl.isJsonArray -> argEl.toString()
                                else -> ""
                            }
                            if (arg.isNotEmpty()) {
                                account(arg.length)
                                acc.arguments.append(arg)
                            }
                        }
                    }
                }
            }
        }
        if (!sawDone && !sawFinish) {
            throw IOException("Provider stream ended before the reply was complete")
        }
        if (calls.isNotEmpty()) {
            val toolCalls = calls.values.map { acc ->
                if (acc.name.isBlank()) {
                    throw NonRetryableLlmException("Provider stream sent a tool call with no name")
                }
                Llm.ToolCall(
                    id = acc.id.ifBlank { java.util.UUID.randomUUID().toString() },
                    name = acc.name.toString(),
                    arguments = acc.arguments.toString().ifBlank { "{}" },
                )
            }
            return Llm.LlmResponse.ToolUse(
                toolCalls = toolCalls,
                reasoning = content.toString().takeIf { it.isNotBlank() },
                truncated = finishReason == "length",
            )
        }
        if (finishReason == "length" && content.isBlank()) {
            throw OutputTruncatedException(
                "HTTP 200, but model \"$model\" hit the $replyTokens-token output ceiling before saying anything.",
            )
        }
        val text = content.toString().ifBlank { reasoning.toString() }
        if (text.isBlank()) {
            throw ModelReplyException(
                "HTTP 200, but model \"$model\" returned no text: the provider stream sent no text.",
            )
        }
        return Llm.LlmResponse.Text(text, done = finishReason == null || finishReason == "stop")
    }

    /** Parses a non-SSE 200 body when a gateway ignores `stream: true`. */
    private fun parseStreamFallback(
        code: Int,
        body: String,
        tools: List<Llm.ToolSpec>,
    ): Llm.LlmResponse {
        val json = try {
            JsonParser.parseString(body).asJsonObject
        } catch (e: Exception) {
            throw NonRetryableLlmException(
                "LLM reply was not a completion object (HTTP $code, ${body.length} chars read): " +
                    "it is not valid JSON. Nothing was run.",
            )
        }
        json.get("model")?.takeIf { it.isJsonPrimitive }?.asString
            ?.trim()?.takeIf { it.isNotBlank() }?.let { answeredModel = it }
        val choicesEl = json.get("choices")
        if (choicesEl == null || !choicesEl.isJsonArray || choicesEl.asJsonArray.size() == 0) {
            throw NonRetryableLlmException(
                "LLM returned no choices (HTTP $code, ${body.length} chars read). Nothing was run.",
            )
        }
        val choice = choicesEl.asJsonArray[0].asJsonObject
        val finish = choice.get("finish_reason")?.takeIf { !it.isJsonNull }?.asString ?: "stop"
        val msg = choice.getAsJsonObject("message")
            ?: throw NonRetryableLlmException(
                "HTTP $code without an assistant message (finish_reason=$finish): ${body.take(240)}",
            )
        val rawContent = CompletionText.content(msg)
        val content = rawContent.ifBlank { CompletionText.reasoning(msg) }
        val toolCallsEl = msg.get("tool_calls")
        if (toolCallsEl != null && !toolCallsEl.isJsonNull && !toolCallsEl.isJsonArray) {
            throw NonRetryableLlmException(
                "HTTP $code reply has a non-array tool_calls field: ${body.take(240)}",
            )
        }
        val toolCallsArr = toolCallsEl?.takeIf { it.isJsonArray }?.asJsonArray
        if (finish == "length" && rawContent.isBlank() &&
            (toolCallsArr == null || toolCallsArr.size() == 0)
        ) {
            throw OutputTruncatedException(
                "HTTP $code, but model \"$model\" hit the $replyTokens-token output ceiling before " +
                    "saying anything (${CompletionText.emptyReplyReason(body)}).",
            )
        }
        if (content.isBlank() && (toolCallsArr == null || toolCallsArr.size() == 0)) {
            throw ModelReplyException(
                "HTTP $code, but model \"$model\" returned no text: the provider sent an empty message " +
                    "(${CompletionText.emptyReplyReason(body)}).",
            )
        }
        if (toolCallsArr != null && toolCallsArr.size() > 0) {
            val calls = try {
                toolCallsArr.map { tcEl ->
                    val tc = tcEl.asJsonObject
                    val fn = tc.getAsJsonObject("function")
                        ?: throw NonRetryableLlmException("tool_call has no function object")
                    Llm.ToolCall(
                        id = tc.get("id")?.takeIf { !it.isJsonNull }?.asString
                            ?: java.util.UUID.randomUUID().toString(),
                        name = fn.get("name").asString,
                        arguments = fn.get("arguments")?.takeIf { !it.isJsonNull }?.asString ?: "{}",
                    )
                }
            } catch (e: NonRetryableLlmException) {
                throw e
            } catch (e: Exception) {
                throw NonRetryableLlmException(
                    "HTTP $code reply had a malformed tool call. Nothing was run.",
                )
            }
            return Llm.LlmResponse.ToolUse(
                calls,
                reasoning = content.takeIf { it.isNotBlank() },
                truncated = finish == "length",
            )
        }
        if (!content.contains("<tool_call>")) {
            return Llm.LlmResponse.Text(content, done = finish == "stop")
        }
        val leaked = ToolCallParser.parse(content, tools.map { it.name }.toSet())
        return leaked as? Llm.LlmResponse.ToolUse ?: throw NonRetryableLlmException(
            "provider returned tool-call markup that could not be parsed " +
                "(${content.length} chars, no call extracted); refusing to show it as an answer",
        )
    }

    /**
     * What a probe proved: the reply, and the model the provider says answered.
     * A router alias chooses the model, so the alias alone does not say which
     * coder spoke.
     */
    data class Probe(val text: String, val answeredModel: String)

    /**
     * C-2 (code review, 2026-11-20): start an OkHttp call without blocking the
     * thread, and cancel it when the coroutine is cancelled. `execute()` cannot
     * observe coroutine cancellation at all, which is why STOP used to wait for
     * the in-flight read to finish.
     */
    companion object {
        private const val MAX_ATTEMPTS = 4

        /** The build-size reply: one screen file in one answer. */
        const val MAX_OUTPUT_TOKENS = 8_192

        /** The old ceiling, kept for a route that refuses 8,192. */
        const val SMALL_OUTPUT_TOKENS = 2_048
        /** C-2: wall-clock budget for one [step], retries and backoff included. */
        internal const val REQUEST_BUDGET_MS = 150_000L
        /** C-2: the Setup probe asks for 8 tokens; 30 s is generous for that. */
        private const val PROBE_BUDGET_MS = 30_000L

        /**
         * C-2: the one cancellable HTTP exchange. `execute()` cannot observe
         * coroutine cancellation at all, which is why STOP used to wait for the
         * in-flight read to finish; this cancels the OkHttp Call instead, and
         * closes a response that arrives too late for a cancelled caller.
         */
        private suspend fun Call.awaitResponse(): Response = suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { Attempt.of("cancel the in-flight model call") { cancel() } }
            enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (!cont.isCancelled) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    if (cont.isCancelled) response.close() else cont.resume(response)
                }
            })
        }

        /**
         * M-1: a completion body is read up to this many bytes, then the read
         * stops. UTF-8 yields at most one char per byte, so the char cap
         * below can only cut what the byte cap already bounded.
         */
        internal const val MAX_RESPONSE_BYTES = 2_000_000
        internal const val MAX_RESPONSE_CHARS = 1_000_000

        /** A probe only keeps 600 chars, so this ceiling is generous. */
        internal const val PROBE_BODY_BYTES = 64_000

        /**
         * True for a router alias where the provider chooses the model.
         * `openrouter/free` is OpenRouter's own alias; any id whose last path
         * segment is exactly `free` is treated the same way. A concrete free
         * model ends in `:free`, so it is NOT a router alias.
         */
        internal fun isFreeRouter(model: String): Boolean {
            val id = model.trim().lowercase()
            return id == "openrouter/free" || id.substringAfterLast('/') == "free"
        }

        /**
         * 0.9.51: the exact completion object BrainFacts can read. Health used
         * to parse the raw body (cut at 600 chars) or a streamed text fragment,
         * so a real answer was recorded as "no text" and the next send was
         * refused. This keeps only what diagnoses a reply: the text, the tool
         * calls and the finish reason.
         */
        internal fun healthBody(response: Llm.LlmResponse): String {
            val content = when (response) {
                is Llm.LlmResponse.Text -> response.content
                is Llm.LlmResponse.ToolUse -> response.reasoning.orEmpty()
            }
            val calls = (response as? Llm.LlmResponse.ToolUse)?.toolCalls.orEmpty()
            val finish = when (response) {
                is Llm.LlmResponse.Text -> if (response.done) "stop" else "length"
                is Llm.LlmResponse.ToolUse -> if (response.truncated) "length" else "tool_calls"
            }
            val message = JsonObject().apply {
                addProperty("role", "assistant")
                addProperty("content", content)
                if (calls.isNotEmpty()) {
                    add("tool_calls", com.google.gson.JsonArray().apply {
                        calls.forEach { tc ->
                            add(JsonObject().apply {
                                addProperty("id", tc.id)
                                addProperty("type", "function")
                                add("function", JsonObject().apply {
                                    addProperty("name", tc.name)
                                    addProperty("arguments", tc.arguments)
                                })
                            })
                        }
                    })
                }
            }
            val choice = JsonObject().apply {
                addProperty("index", 0)
                add("message", message)
                addProperty("finish_reason", finish)
            }
            return JsonObject().apply {
                add("choices", com.google.gson.JsonArray().apply { add(choice) })
            }.toString()
        }

        /**
         * 0.9.51: turns a non-streaming completion into the same shape, without
         * the 600-char cut that used to break the JSON. A body that is not a
         * completion object is kept as-is (it is a real failure to show).
         */
        internal fun normalizeCompletionBody(raw: String): String {
            return try {
                val json = JsonParser.parseString(raw).asJsonObject
                val choice = json.getAsJsonArray("choices")?.firstOrNull()?.asJsonObject
                    ?: return raw.take(600)
                val msg = choice.getAsJsonObject("message")
                val content = CompletionText.of(msg)
                val calls = msg?.getAsJsonArray("tool_calls")?.mapNotNull { el ->
                    val tc = el.asJsonObject
                    val fn = tc.getAsJsonObject("function") ?: return@mapNotNull null
                    Llm.ToolCall(
                        id = tc.get("id")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty(),
                        name = fn.get("name")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty(),
                        arguments = fn.get("arguments")?.takeIf { it.isJsonPrimitive }?.asString ?: "{}",
                    )
                }.orEmpty()
                val finish = choice.get("finish_reason")?.takeIf { it.isJsonPrimitive }?.asString
                healthBody(
                    if (calls.isNotEmpty()) {
                        Llm.LlmResponse.ToolUse(calls, content.takeIf { it.isNotBlank() }, finish == "length")
                    } else {
                        Llm.LlmResponse.Text(content, done = finish == null || finish == "stop")
                    },
                )
            } catch (e: Exception) {
                raw.take(600)
            }
        }

        /**
         * Reads at most [maxBytes] of [body] and closes nothing (the caller's
         * `use` closes). A body that produced more is handed on with the
         * honest truncation marker instead of looking complete.
         */
        internal fun readBounded(
            body: okhttp3.ResponseBody?,
            maxBytes: Int = MAX_RESPONSE_BYTES,
        ): String {
            if (body == null) return ""
            val buffer = okio.Buffer()
            val source = body.source()
            var overflow = false
            while (buffer.size < maxBytes) {
                val read = source.read(buffer, (maxBytes - buffer.size).toLong())
                if (read == -1L) break
            }
            if (buffer.size >= maxBytes) {
                // One more byte tells us whether the ceiling cut anything.
                overflow = source.read(okio.Buffer(), 1L) != -1L
            }
            val text = buffer.readUtf8()
            if (!overflow) return text
            // #92: the marker used to name MAX_RESPONSE_CHARS (the later char
            // cap) even when the BYTE cap is what stopped the read. Name the
            // cap that actually fired, and say when the char cap shortened
            // the text as well.
            val cut = if (text.length > MAX_RESPONSE_CHARS) {
                "\n…(truncated: the read stopped at $maxBytes bytes, and only the first " +
                    "$MAX_RESPONSE_CHARS chars of the reply are shown — narrow the request or page " +
                    "through the rest)"
            } else {
                "\n…(truncated: the read stopped at $maxBytes bytes — the provider sent more than shown)"
            }
            return if (text.length > MAX_RESPONSE_CHARS) text.take(MAX_RESPONSE_CHARS) + cut else text + cut
        }

        /**
         * L-5 (code review, 2026-11): marks a DETERMINISTIC failure (HTTP
         * 4xx other than 429) that retrying cannot fix — [step] rethrows it
         * immediately instead of burning the retry budget on it.
         */
        /**
         * NVIDIA's Nemotron 3 Ultra page requires chat_template_kwargs with
         * enable_thinking=true and force_nonempty_content=true when a request
         * carries tools, or it can return empty content or no parsed tool call.
         * Only NVIDIA's Nemotron 3 Ultra ids get this NVIDIA-specific field.
         */
        internal fun nvidiaToolKwargs(model: String): JsonObject? {
            val id = model.trim().lowercase()
            if (!id.startsWith("nvidia/nemotron-3-ultra")) return null
            return JsonObject().apply {
                addProperty("enable_thinking", true)
                addProperty("force_nonempty_content", true)
            }
        }

        /** Shared client — one connection pool for every CloudLlm instance. */
        private val client: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            // Longer than one step's request budget so the budget decides
            // when the call ends, not the transport read timeout.
            .readTimeout(REQUEST_BUDGET_MS + 30_000, TimeUnit.MILLISECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .dns(NetworkGuard.PublicDns)
            // H-5: a 307 would re-send the prompt body (and the key) to
            // whatever host the redirect names. A redirect is an answer we
            // refuse, not one we follow.
            .followRedirects(false)
            .build()

        /**
         * v0.7.0 — a REAL one-round-trip verification of key + model, fired
         * when a key is saved or a cloud model is picked. Verifiable
         * execution, applied to configuration: the Setup screen shows the
         * model's actual reply (or the actual error string from the provider), never
         * a guess. One attempt — a probe failing IS the answer, except that a
         * model cut off at its own output ceiling gets one retry with real
         * room before it is judged.
         *
         * Cost: ~8 output tokens. On the free default model, $0. On the paid
         * flagship, ~4 thousandths of a cent.
         */
        suspend fun probe(apiKey: String, baseUrl: String, model: String): Result<String> =
            probeAt(apiKey, baseUrl, model)

        /** Same probe, but names the concrete model when a router chose one. */
        suspend fun probeAnswer(
            apiKey: String,
            baseUrl: String,
            model: String,
        ): Result<Probe> = probeAnswerAt(apiKey, baseUrl, model)

        /** The model hit its output ceiling with nothing to show for it. */
        private class CutOffReply(maxTokens: Int) :
            ModelReplyException("cut off at $maxTokens tokens before answering")

        suspend fun probeAt(
            apiKey: String,
            baseUrl: String,
            model: String,
            provider: host.vorv.llm.provider.Provider? = null,
            client: OkHttpClient? = null,
        ): Result<String> =
            probeAnswerAt(apiKey, baseUrl, model, provider, client).map { it.text }

        /**
         * Same one-call proof, against any address that speaks this format.
         * [client] is a test seam, exactly as in the [CloudLlm] constructor:
         * production passes none, so the shared guarded client (PublicDns)
         * does the request.
         */
        suspend fun probeAnswerAt(
            apiKey: String,
            baseUrl: String,
            model: String,
            provider: host.vorv.llm.provider.Provider? = null,
            client: OkHttpClient? = null,
        ): Result<Probe> =
            withContext(Dispatchers.IO) {
                if (apiKey.isBlank() && provider?.needsKey != false) {
                    return@withContext Result.failure(IllegalStateException("No API key saved yet."))
                }
                // A-266: this function promises a Result, so a refused key is
                // one. ApiKey.normalize throws for a value with interior
                // whitespace; that exception used to escape here and kill the
                // caller's coroutine (and the process) instead of the field
                // showing the sentence normalize wrote.
                try {
                    host.vorv.llm.provider.ApiKey.normalize(apiKey)
                } catch (e: IllegalArgumentException) {
                    return@withContext Result.failure(e)
                }
                host.vorv.llm.provider.ProviderUrl.rejectionReason(baseUrl)?.let {
                    return@withContext Result.failure(IllegalArgumentException(it))
                }
                // 8 tokens was enough for "VORV_KEY_OK" and nothing else: a
                // model that emits a short preamble (or a gateway that adds
                // reasoning) hit the ceiling with an empty content and looked
                // "retired". 64 costs a fraction of a cent and leaves room to
                // speak; a TEST model at 64 may still be cut off, so one retry
                // with real room follows below.
                suspend fun ask(maxTokens: Int): Result<Probe> {
                    val body = JsonObject().apply {
                        addProperty("model", model)
                        addProperty("temperature", 0f)
                        addProperty("max_tokens", maxTokens)
                        add("messages", com.google.gson.JsonArray().apply {
                            add(JsonObject().apply {
                                addProperty("role", "user")
                                addProperty("content", "Reply with exactly: VORV_KEY_OK")
                            })
                        })
                    }.toString()
                    val url = host.vorv.llm.provider.ProviderRegistry.chatCompletionsUrl(baseUrl)
                    val req = host.vorv.llm.provider.BrainHttp
                        .applyAuth(Request.Builder().url(url), provider, apiKey)
                        .addHeader("Content-Type", "application/json")
                        .post(body.toRequestBody("application/json".toMediaType()))
                        .build()
                    // M-1: a probe reads at most PROBE_BODY_BYTES; C-2: it also
                    // gets a wall and a cancellable transport, like `step`.
                    val http = client ?: Companion.client
                    return withTimeout(PROBE_BUDGET_MS) { http.newCall(req).awaitResponse() }.use { res ->
                        val text = readBounded(res.body, PROBE_BODY_BYTES)
                        val exchange = BrainFacts.Exchange(
                            url = url,
                            model = model,
                            authorizationSent = apiKey.isNotBlank(),
                            code = res.code,
                            // 0.9.51: a probe reply is a completion too. A
                            // reasoning model can exceed 600 chars before it
                            // says VORV_KEY_OK; cutting that mid-JSON made a
                            // working key look retired.
                            body = if (res.isSuccessful) {
                                normalizeCompletionBody(text)
                            } else {
                                text.take(600)
                            },
                        )
                        BrainState.recordProbe(exchange)
                        if (!res.isSuccessful) {
                            return Result.failure(
                                LlmHttpException(res.code, text.take(300)),
                            )
                        }
                        val json = try {
                            JsonParser.parseString(text).asJsonObject
                        } catch (e: Exception) {
                            return Result.failure(
                                ModelReplyException(
                                    "HTTP 200, but the reply was not valid JSON (${text.length} chars read). " +
                                        "The key reached a server, but it did not answer like an OpenAI-compatible provider.",
                                ),
                            )
                        }
                        val choices = json.get("choices")?.takeIf { it.isJsonArray }?.asJsonArray
                        if (choices == null || choices.size() == 0) {
                            // A-182: ModelRescue only recognises ModelReplyException,
                            // so a 200 with no choices was never rescued. Name the
                            // failure with the type the rescue path understands.
                            return Result.failure(
                                ModelReplyException("No choices in response: ${text.take(200)}"),
                            )
                        }
                        val message = choices[0].asJsonObject.get("message")
                        // A gateway may send content as parts, or put the whole
                        // reply in "reasoning" — both used to read as "no text".
                        val content = CompletionText.of(message)
                        // Even for a router alias, this names the exact model
                        // that served the request.
                        val answered = json.get("model")?.takeIf { it.isJsonPrimitive }
                            ?.asString?.trim().orEmpty()
                        if (content.isBlank()) {
                            if (CompletionText.finishReason(text) == "length") {
                                // Cut off before it said anything: the key and
                                // the model are fine, the allowance was not.
                                return Result.failure(CutOffReply(maxTokens))
                            }
                            // 0.9.18: an HTTP 200 with an empty answer is NOT
                            // proof the key works. Name what actually came
                            // back instead of blaming the model id blind.
                            return Result.failure(
                                ModelReplyException(
                                    "HTTP 200, but model \"$model\" returned no text " +
                                        "(${CompletionText.emptyReplyReason(text)}). " +
                                        "The key is not the problem. If the provider says the model is unknown, " +
                                        "tap Refresh list and pick one it still serves.",
                                ),
                            )
                        }
                        Result.success(Probe(content, answered))
                    }
                }
                try {
                    val first = ask(64)
                    // A free router can pick a model that returns nothing on
                    // one request. Ask the same alias again before judging it:
                    // rescuing the owner onto another id is a bigger change
                    // than one retry.
                    val asked = if (
                        isFreeRouter(model) &&
                        first.exceptionOrNull() is ModelReplyException &&
                        first.exceptionOrNull() !is CutOffReply
                    ) {
                        ask(64)
                    } else {
                        first
                    }
                    if (asked.exceptionOrNull() !is CutOffReply) return@withContext asked
                    // One retry with room to answer. The 2026-11-23 screenshot
                    // showed a working model cut off inside the probe's own
                    // ceiling, and the app told the owner it was retired.
                    val retry = ask(512)
                    val retryErr = retry.exceptionOrNull()
                    if (retryErr is CutOffReply) {
                        return@withContext Result.failure(
                            ModelReplyException(
                                "HTTP 200, but model \"$model\" was still cut off at 512 tokens " +
                                    "without answering (finish_reason=length): it spends its allowance on " +
                                    "reasoning before it speaks. The key works. Pick a model that answers " +
                                    "directly.",
                            ),
                        )
                    }
                    retry
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
    }
}
