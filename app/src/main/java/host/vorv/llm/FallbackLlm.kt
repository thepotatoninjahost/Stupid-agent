package host.vorv.llm

/**
 * v0.7.0 — the hybrid engine wrapper: cloud first, offline brain as backup.
 *
 * Why this exists: before v0.7.0 the mode switch was a manual, global choice
 * and a cloud task that lost signal mid-run simply died. FallbackLlm makes
 * the resilience per-step: every kernel iteration goes to the cloud engine
 * first; if the cloud call fails with anything OTHER than an authorization
 * problem (bad key, revoked key — those must surface loudly in Setup, not be
 * papered over by a silent engine switch), the SAME step is retried once on
 * the local engine with the history compacted to fit its small context.
 *
 * Honesty rules baked in:
 *  - [onEngineSwitch] fires on every takeover so the switch and its REAL
 *    reason land in the episode log — a fallback is visible, never silent.
 *  - Auth errors are rethrown, never fallen back: a broken key must be
 *    fixed by the user in Setup, not masked by the offline engine.
 *  - [lastEngineUsed] reports which engine actually produced each step.
 *
 * Context budget: the wrapper advertises the PRIMARY engine's budget so the
 * kernel compacts for cloud (100K) and cloud conversations get the full
 * window. When the secondary takes over, [compactFor] re-compacts the
 * history to the secondary's budget on the fly — preserving the system
 * message and never orphaning a tool result from its tool call.
 */
class FallbackLlm(
    private val primary: Llm,
    private val secondary: Llm,
    /**
     * Which primary failures take over on the secondary. The cloud→local
     * wrapper accepts any non-auth failure; the local→online wrapper set by
     * ModelRepository accepts only prompt-too-long, so an ordinary local
     * error is never hidden by a silent engine swap.
     */
    private val fallbackWhen: (Throwable) -> Boolean = { true },
) : Llm {

    override val label: String = "${primary.label} → ${secondary.label}"

    /** The kernel compacts for the primary engine; the secondary self-compacts in [step]. */
    override val contextTokenBudget: Int get() = primary.contextTokenBudget

    /** The primary engine's roster-aware budget is the one the kernel must compact to. */
    override fun promptBudget(tools: List<Llm.ToolSpec>): Int = primary.promptBudget(tools)

    override suspend fun prepare() { primary.prepare() }

    override val maxOutputTokens: Int get() = primary.maxOutputTokens

    override val callBudgetMs: Long get() = primary.callBudgetMs

    /** Invoked on every primary→secondary takeover (ViewModel wires it to the episode log). */
    @Volatile
    var onEngineSwitch: ((primaryLabel: String, secondaryLabel: String, reason: String) -> Unit)? = null

    /** Which engine produced the most recent step — for honest trace labels. */
    @Volatile
    var lastEngineUsed: String = primary.label
        private set

    override suspend fun step(messages: List<Llm.Message>, tools: List<Llm.ToolSpec>): Llm.LlmResponse {
        return try {
            primary.step(messages, tools).also { lastEngineUsed = primary.label }
        } catch (e: kotlinx.coroutines.CancellationException) {
            // STOP button / timeout: cancellation is never a fallback trigger.
            throw e
        } catch (e: Exception) {
            if (isAuthError(e) || !fallbackWhen(e)) throw e
            val reason = e.message ?: e.javaClass.simpleName
            // Tell the owner a switch happened BEFORE loading anything, so a
            // secondary that fails to start cannot hide the detour.
            runCatching { onEngineSwitch?.invoke(primary.label, secondary.label, reason) }
            // #107: the secondary's budget is only real AFTER it has loaded
            // (a 16384-token engine was being compacted for the 4096-token
            // pre-load guess, throwing most of the history away). Prepare
            // first, then ask the budget WITH this call's roster: on the local
            // engine the tool schemas are prompt tokens too.
            secondary.prepare()
            val compacted = compactFor(messages, secondary.promptBudget(tools))
            secondary.step(compacted, tools).also { lastEngineUsed = secondary.label }
        }
    }

    override suspend fun stepStreaming(
        messages: List<Llm.Message>,
        tools: List<Llm.ToolSpec>,
        onDelta: suspend (String) -> Unit,
    ): Llm.LlmResponse {
        var emitted = false
        val forward: suspend (String) -> Unit = { text ->
            if (text.isNotEmpty()) {
                emitted = true
                onDelta(text)
            }
        }
        return try {
            primary.stepStreaming(messages, tools, forward).also { lastEngineUsed = primary.label }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // Never mix two engines' partial text in one live bubble.
            if (emitted || isAuthError(e) || !fallbackWhen(e)) throw e
            val reason = e.message ?: e.javaClass.simpleName
            host.vorv.tools.Attempt.of("tell the owner the engine switched") {
                onEngineSwitch?.invoke(primary.label, secondary.label, reason)
            }
            secondary.prepare()
            val compacted = compactFor(messages, secondary.promptBudget(tools))
            secondary.stepStreaming(compacted, tools, forward).also { lastEngineUsed = secondary.label }
        }
    }

    companion object {
        /**
         * Auth failures must NOT trigger a fallback — swapping engines would
         * hide a broken key behind working offline answers and the user would
         * never learn the cloud side is dead. CloudLlm reports non-retryable
         * HTTP errors as "LLM HTTP <code>: <body>"; these signatures cover
         * the provider's 401/403 and its "invalid api key" body strings.
         */
        internal fun isAuthError(e: Throwable): Boolean {
            val m = e.message?.lowercase() ?: return false
            return m.contains("http 401") || m.contains("http 403") ||
                m.contains("unauthorized") || m.contains("invalid api key") ||
                m.contains("invalid_api_key") || m.contains("authorization token")
        }

        /**
         * Pairing-safe history compaction for the small-context secondary.
         *
         * Rules:
         *  1. The system message (Vorv's identity + hard rules) is always kept.
         *  2. The most RECENT messages are kept; the oldest are dropped.
         *  3. A window never STARTS with a tool result whose tool call was
         *     dropped — OpenAI-style protocols (and GenieX's chat template)
         *     reject orphaned tool messages, so leading role="tool" entries
         *     are trimmed until the window starts at a user or assistant
         *     message.
         *  4. If even the newest message alone busts the budget, it is still
         *     sent — the kernel already truncates oversized single payloads,
         *     and dropping the newest message would answer a different
         *     question than the one being asked.
         *
         * Budget arithmetic is deliberately conservative (3 chars ≈ 1 token
         * vs. the usual ~4) so a "fits" verdict errs toward extra trimming.
         */
        internal fun compactFor(messages: List<Llm.Message>, tokenBudget: Int): List<Llm.Message> {
            val budgetChars = tokenBudget * 3
            fun size(m: Llm.Message): Int =
                m.content.length + m.toolCalls.sumOf { it.arguments.length + it.name.length }

            if (messages.sumOf(::size) <= budgetChars) return messages

            val system = messages.firstOrNull { it.role == "system" }
            // #93: the system message is PREPENDED below, so it must be removed
            // from the window wherever it sits. The old condition only dropped
            // it when it was first; a system message in any later position was
            // kept in `rest` and then prepended again — sent twice.
            val rest = if (system != null) messages.filter { it !== system } else messages

            val window = ArrayDeque<Llm.Message>()
            var used = system?.let(::size) ?: 0
            for (m in rest.asReversed()) {
                val s = size(m)
                if (window.isNotEmpty() && used + s > budgetChars) break
                window.addFirst(m)
                used += s
            }
            // Rule 3: no orphaned tool results at the window's head.
            while (window.isNotEmpty() && window.first().role == "tool") {
                val dropped = window.removeFirst()
                used -= size(dropped)
            }
            if (window.isEmpty()) {
                // Degenerate budget: keep only the newest message so the
                // secondary still answers the ACTUAL current question.
                val newest = rest.lastOrNull() ?: return messages
                if (newest.role == "tool") {
                    // A-168: a tool result without the assistant call that
                    // requested it is an orphan the API rejects. Keep the call
                    // too (the pair is the smallest valid exchange), or send
                    // nothing rather than starting a request with a tool role.
                    val call = rest.dropLast(1).lastOrNull { it.role == "assistant" }
                    if (call != null) {
                        window.add(call)
                        window.add(newest)
                    }
                } else {
                    window.add(newest)
                }
            }
            return if (system != null) listOf(system) + window.toList() else window.toList()
        }
    }
}
