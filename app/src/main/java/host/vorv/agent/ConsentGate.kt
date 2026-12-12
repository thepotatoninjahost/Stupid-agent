package host.vorv.agent

import host.vorv.AgentState
import host.vorv.PendingConfirmation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import java.util.UUID

/**
 * What actually happened to a consent question.
 *
 * A-41: a Boolean could not tell a refusal from nobody answering. The tools
 * turned both into "User DENIED", so a phone left untouched for a minute made
 * the model tell the owner they refused something they never saw. The gate now
 * reports the difference; [request] keeps the old Boolean shape for callers
 * that only need "may I act?", and [requestDecision] is the honest one.
 *
 * A-198: the bridge itself can fail — a UI glitch while the dialog opens. That
 * is neither an answer nor a denial, so it has its own state, and the cause
 * travels with it.
 *
 * [UNEXPLAINED]: the model wrote no plan (or left a line blank). The owner's
 * rule says he is shown a plan, not a raw command — with no plan there is
 * nothing to show and nothing may run.
 */
sealed class ConsentDecision {
    object ALLOWED : ConsentDecision()
    object DENIED : ConsentDecision()
    object NO_ANSWER : ConsentDecision()
    object UNEXPLAINED : ConsentDecision()

    /** The consent bridge threw; [reason] is what it said. */
    data class FAILED(val reason: String) : ConsentDecision()
}

/**
 * The one consent dialog. A tool asks; the screen shows the question; the
 * answer comes back to the same call. Three rules it enforces for every tool:
 *
 * - one dialog at a time, so an answer can never land on the wrong question;
 * - silence is "no" — after [timeoutMs] the call returns false (or
 *   [ConsentDecision.NO_ANSWER]) and the dialog is taken down (fail closed: a
 *   consent nobody answered must not act);
 * - a question about a tool action carries the model's five plan lines
 *   ([ConsentPlan]); the raw command stays folded beside them.
 */
class ConsentGate(
    private val state: MutableStateFlow<AgentState>,
    private val timeoutMs: Long = 60_000L,
) {
    private val mutex = Mutex()

    /** Backwards-compatible shape: only ALLOWED is true. */
    suspend fun request(message: String): Boolean =
        requestDecision(message) == ConsentDecision.ALLOWED

    /**
     * Ask about a tool action. The plan must be complete; an unexplained action
     * never opens a dialog, because a yes/no on nothing is not consent.
     */
    suspend fun request(request: ConsentRequest): ConsentDecision {
        if (!request.plan.complete) return ConsentDecision.UNEXPLAINED
        return ask(
            message = request.message,
            plan = request.plan,
            rawLabel = request.rawLabel,
            rawDetail = request.rawDetail,
            offerSessionGrant = request.offerSessionGrant,
        )
    }

    /** A question the owner himself started (data wipe): plain text, no plan. */
    suspend fun requestDecision(message: String): ConsentDecision =
        ask(message = message, plan = null, rawLabel = null, rawDetail = null, offerSessionGrant = false)

    private suspend fun ask(
        message: String,
        plan: ConsentPlan?,
        rawLabel: String?,
        rawDetail: String?,
        offerSessionGrant: Boolean,
    ): ConsentDecision = mutex.withLock {
        val deferred = CompletableDeferred<Boolean>()
        val pending = PendingConfirmation(
            id = UUID.randomUUID().toString(),
            message = message,
            response = deferred,
            plan = plan,
            rawLabel = rawLabel,
            rawDetail = rawDetail,
            offerSessionGrant = offerSessionGrant,
        )
        state.update { it.copy(pendingConfirmation = pending) }
        try {
            when (withTimeout(timeoutMs) { deferred.await() }) {
                true -> ConsentDecision.ALLOWED
                false -> ConsentDecision.DENIED
            }
        } catch (_: TimeoutCancellationException) {
            ConsentDecision.NO_ANSWER
        } finally {
            state.update {
                if (it.pendingConfirmation?.id == pending.id) it.copy(pendingConfirmation = null) else it
            }
        }
    }

    /**
     * The screen's answer. Ignores an id that is no longer on screen, and
     * completes the deferred OUTSIDE `update`: that lambda can be re-run on
     * CAS contention, and a side effect inside a retried block is a defect
     * (finding 27). The deferred is idempotent, but the answer must be given
     * once, from one place.
     */
    fun respond(id: String, allowed: Boolean) {
        val pending = state.value.pendingConfirmation
        if (pending == null || pending.id != id) return
        state.update { s ->
            if (s.pendingConfirmation?.id == id) s.copy(pendingConfirmation = null) else s
        }
        pending.response.complete(allowed)
    }
}
