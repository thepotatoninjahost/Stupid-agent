package host.vorv.tools

import com.google.gson.JsonObject

/**
 * A single piece of evidence the agent can attach to a statement.
 * The UI uses this to render citation chips — tappable proof.
 */
data class Citation(
    val type: String,        // "memory" | "web" | "exec" | "file" | "uncited"
    val ref: String,         // memory ID, URL, tool-call ID, file URI
    val label: String,      // human-readable short label
)

/**
 * Result of running a tool. Always real — never invented.
 */
data class ToolResult(
    val ok: Boolean,
    val output: String,
    val durationMs: Long,
    val stderr: String = "",
    val error: String? = null,
    val citation: Citation? = null,
    val exitCode: Int = if (ok) 0 else 1,
)

/**
 * Context handed to every tool invocation. Tools stay stateless;
 * the context carries everything they need.
 *
 * v0.6.0: [confirm] is the user-consent bridge (audit findings H-1, L-2, L-3).
 * Tools that perform user-visible side effects (intents, dialer, share,
 * launching apps) MUST call it and honor a `false` return. When null
 * (e.g. in unit tests without a UI), sensitive tools must deny by default.
 */
data class ToolContext(
    val taskId: String,
    val iteration: Int,
    val workspaceUri: String?,       // SAF URI — null if no folder granted
    val confirm: (suspend (message: String) -> Boolean)? = null,
    /**
     * A-41: the three-state bridge. [confirm] cannot distinguish a refusal
     * from a dialog nobody answered, and tools told the model "User DENIED"
     * for both. When the app supplies this, [askConsent] reports NO_ANSWER.
     */
    val decide: (suspend (message: String) -> host.vorv.agent.ConsentDecision)? = null,
    /**
     * The plan-aware bridge. Preferred over [decide]: it carries the model's
     * five plain-English lines AND the raw command separately, so the dialog
     * can fold the raw part away (docs/RULES.md, consent).
     */
    val decidePlan: (suspend (request: host.vorv.agent.ConsentRequest) -> host.vorv.agent.ConsentDecision)? = null,
) {
    /**
     * Asks about a tool action that needs the owner's permission.
     *
     * The five lines must come from the MODEL's own input. If [plan] is null or
     * incomplete this returns [host.vorv.agent.ConsentDecision.UNEXPLAINED]
     * WITHOUT opening a dialog: an action the model cannot explain must not run,
     * and the owner must not be asked to approve something unexplained.
     *
     * The raw detail is passed beside the plan, never inside it.
     */
    suspend fun askConsent(
        plan: host.vorv.agent.ConsentPlan?,
        rawLabel: String,
        rawDetail: String,
        offerSessionGrant: Boolean = false,
    ): host.vorv.agent.ConsentDecision {
        if (plan == null || !plan.complete) return host.vorv.agent.ConsentDecision.UNEXPLAINED
        val request = host.vorv.agent.ConsentRequest(plan, rawLabel, rawDetail, offerSessionGrant)
        return try {
            decidePlan?.let { return it(request) }
            decide?.let { return it(request.message) }
            // Legacy/test bridge: a Boolean can only mean allowed or denied.
            if (confirm?.invoke(request.message) == true) {
                host.vorv.agent.ConsentDecision.ALLOWED
            } else {
                host.vorv.agent.ConsentDecision.DENIED
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            host.vorv.agent.ConsentDecision.FAILED(e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * Asks for consent, distinguishing allowed, denied and nobody answered.
     *
     * A-198: the bridge is called inside this contract, so a bridge that throws
     * becomes [ConsentDecision.FAILED] WITH its cause instead of an exception
     * out of a tool. A stop mid-dialog is a cancellation, not a bridge fault,
     * and still propagates.
     */
    suspend fun askConsent(message: String): host.vorv.agent.ConsentDecision {
        return try {
            decide?.let { return it(message) }
            // Legacy/test bridge: a Boolean can only mean allowed or denied.
            if (confirm?.invoke(message) == true) {
                host.vorv.agent.ConsentDecision.ALLOWED
            } else {
                host.vorv.agent.ConsentDecision.DENIED
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            host.vorv.agent.ConsentDecision.FAILED(e.message ?: e.javaClass.simpleName)
        }
    }
}

/**
 * A-198: the sentence a tool returns when the consent dialog itself failed.
 * The cause is named — dropping it made a bridge crash look like an answer.
 */
internal fun consentFailureText(
    reason: String,
    what: String,
    nothingHappened: String = "Nothing ran.",
): String =
    "The consent dialog failed ($reason) — refusing to run $what (fail closed). $nothingHappened"

/** A-41: the sentence a tool returns when the dialog timed out unanswered. */
internal fun noAnswerText(what: String): String =
    "No answer: the consent dialog timed out, so $what did not run. " +
        "This is NOT a refusal by the user — ask again if it is still wanted."

/**
 * The owner's rule: he is shown a plan, not a raw command. A tool call with no
 * plan gets this answer and nothing runs. The five fields are named so the
 * model can fix its next call instead of repeating the same mistake.
 */
internal fun noPlanText(what: String): String =
    "Vorv could not explain what it was about to do, so $what did not run. " +
        "Nothing was done. The permission request carried no plan: the 'plan' object needs " +
        "all five lines — what (what you want to do), why, touches (the folder, file, app or " +
        "setting, by name), can_go_wrong, and proof (how you will show it worked). " +
        "Write them in plain English and call the tool again."


/**
 * M-2 (code review, 2026-11): THE shared honest-truncation helper for tool
 * output caps. The old silent `take(n)` calls (web_fetch 8 000 chars,
 * browser_automate 6 000, file_read 50 000) handed the model a cut-off text
 * with no sign anything was missing — so the model believed it had seen the
 * WHOLE page/file and reasoned on that false belief. Every cap now appends
 * an explicit marker naming the cap and the workaround. Pure string logic
 * so unit tests pin the wording.
 */
internal fun capWithMarker(text: String, maxChars: Int): String =
    if (text.length > maxChars) {
        text.take(maxChars) +
            "\n…(truncated at $maxChars chars — the source produced more than shown; narrow the request or page through the rest)"
    } else text

/**
 * Tool contract. Every tool the agent can call implements this.
 *
 * The schema is an OpenAI-style function definition — the LLM
 * gets this list at planning time so it knows what's available.
 *
 * v0.6.0 kernel-enforced guarantees (audit findings: tool timeouts, rate
 * limits, argument validation):
 *  - [timeoutMs]  — wall-clock budget for a single run() call; the kernel
 *                   wraps execution in withTimeoutOrNull and records an
 *                   honest timeout error when exceeded.
 *  - [maxCallsPerTask] — per-task invocation cap; the kernel refuses with an
 *                   honest error rather than letting a confused model spam
 *                   a tool 20 times.
 */
interface Tool {
    val name: String
    val description: String

    /** JSON schema describing input. e.g. {"type":"object","properties":{"query":{"type":"string"}},"required":["query"]} */
    fun schema(): JsonObject

    /** Execute the tool. MUST return real output, never invented. */
    suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult

    /** Wall-clock budget for one call, enforced by the kernel. */
    val timeoutMs: Long get() = 60_000L

    /** Max invocations within a single task, enforced by the kernel. */
    val maxCallsPerTask: Int get() = 20

    /**
     * 0.9.96: whether this call spends the tool's per-task budget.
     *
     * A READ-ONLY action changes nothing, so charging it against the budget
     * that exists to stop a model repeating a MUTATING call was simply wrong:
     * the owner saw "self_update already called 3 times this task (max 3)"
     * after a single read, with the install that follows never reached.
     * A tool whose action is safe to repeat says so here.
     */
    fun exemptFromRateLimit(input: JsonObject): Boolean = false
}
