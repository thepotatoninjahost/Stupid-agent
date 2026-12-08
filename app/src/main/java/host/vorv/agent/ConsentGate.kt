package host.vorv.agent

import host.vorv.AgentState
import host.vorv.PendingConfirmation
import host.vorv.tools.SessionGrants
import host.vorv.tools.ShellTool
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
 * travels with it. The tool contract converts a throw into [FAILED] instead of
 * letting it escape `run()` as an unhandled exception.
 */
sealed class ConsentDecision {
    object ALLOWED : ConsentDecision()
    object DENIED : ConsentDecision()
    object NO_ANSWER : ConsentDecision()

    /** The consent bridge threw; [reason] is what it said. */
    data class FAILED(val reason: String) : ConsentDecision()
}

/**
 * The one consent dialog. A tool asks; the screen shows the question; the
 * answer comes back to the same call. Two rules it enforces for every tool:
 *
 * - one dialog at a time, so an answer can never land on the wrong question;
 * - silence is "no" — after [timeoutMs] the call returns false (or
 *   [ConsentDecision.NO_ANSWER]) and the dialog is taken down (fail closed: a
 *   consent nobody answered must not act).
 */
class ConsentGate(
    private val state: MutableStateFlow<AgentState>,
    private val timeoutMs: Long = 60_000L,
) {
    private val mutex = Mutex()

    /** Backwards-compatible shape: only ALLOWED is true. */
    suspend fun request(message: String): Boolean =
        requestDecision(message) == ConsentDecision.ALLOWED

    suspend fun requestDecision(message: String): ConsentDecision = mutex.withLock {
        val deferred = CompletableDeferred<Boolean>()
        val pending = PendingConfirmation(
            id = UUID.randomUUID().toString(),
            message = message,
            response = deferred,
            // Only the shell consent offers the session grant, and only when
            // no grant is active yet (an active grant means ShellTool never
            // reaches this dialog). CONSENT_PREFIX is the single source of
            // truth shared with the tool — pinned by test.
            offerSessionGrant = !SessionGrants.shellAllCommands &&
                message.startsWith(ShellTool.CONSENT_PREFIX),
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
