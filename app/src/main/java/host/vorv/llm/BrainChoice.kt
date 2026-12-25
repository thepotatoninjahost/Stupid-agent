package host.vorv.llm

/**
 * One resolution point for "which brain answers this message".
 *
 * There is exactly one kind of brain in this build: the cloud provider. The
 * on-phone model was removed on 2026-12-25 by the owner's decision. This object
 * still decides whether the configured provider can actually answer, and says
 * why not in words the owner can read — the header chip, the send gate and
 * Setup → Brain health all read this one answer.
 */
object BrainChoice {

    /** A brain, named, with the single sentence explaining it. */
    data class Resolved(
        /** Always "cloud" in this build. Kept so callers and stored state read the same. */
        val mode: String,
        /** Text for the header chip. Never claims a brain that is not there. */
        val label: String,
        /** Extra sentence under the header, when something must be said. */
        val notice: String? = null,
        /** True only when a message can actually be answered right now. */
        val usable: Boolean,
        /** Why not, in the owner's words, when [usable] is false. */
        val reason: String? = null,
    )

    fun resolve(f: BrainFacts): Resolved = cloudBrain(f)

    /**
     * The one plain line Setup's LLM Engine area shows. Built from the same
     * [Resolved] and display label as the Chat header, so Setup and the header
     * cannot name different models.
     */
    fun setupSummary(
        f: BrainFacts,
        r: Resolved,
        displayLabel: String,
    ): String {
        val provider = f.providerLabel.ifBlank { f.providerId.ifBlank { "the cloud" } }
        return if (r.usable) {
            "Active: $displayLabel on $provider with native function calling."
        } else {
            "No model can answer yet: " +
                (r.reason ?: r.notice ?: "no cloud model is configured")
        }
    }

    private fun cloudBrain(f: BrainFacts): Resolved {
        val provider = f.providerLabel.ifBlank { f.providerId.ifBlank { "cloud" } }
        val model = f.modelId.ifBlank { f.lastExchange?.model.orEmpty() }

        if (f.keyReadError != null) {
            return Resolved(
                "cloud",
                "$provider · key unreadable",
                "key stored but unreadable — re-enter it",
                usable = false,
                reason = "the encrypted store could not be read (${f.keyReadError}) — re-enter the key in Setup",
            )
        }
        if (!f.keyPresent) {
            return Resolved(
                "cloud",
                if (model.isBlank()) "$provider — no key" else "$model (cloud — no key)",
                null,
                usable = false,
                reason = "no key saved for $provider — Setup → provider key → Save & Test",
            )
        }

        // A-56: a nonblank custom address with no model has no usable target at
        // all — BrainTarget.refusal refuses it, so the header must not call the
        // brain usable and let the send fail later.
        if (f.baseUrl.isNotBlank() && model.isBlank()) {
            return Resolved(
                "cloud",
                "$provider · no model chosen",
                "this provider needs a model name",
                usable = false,
                reason = "this provider's address is set but no model is chosen — " +
                    "Setup → Refresh list, then pick one",
            )
        }

        // A hard failure in the most recent request or test is a fact, not a
        // guess: 401/403 (key refused), 404 (model not served), or a 200 with no
        // text (retired model). Anything else (429, 5xx, timeouts) is worth a try.
        //
        // 0.9.54 real screen: after the custom server was down for a moment the
        // chain fell back to NVIDIA and saved NVIDIA's 403 as lastExchange. It
        // then blocked the working custom provider forever ("No brain yet",
        // every send refused with NVIDIA's JSON). Only an exchange for THIS
        // target may judge this target.
        val base = f.baseUrl.trim().trimEnd('/')
        val sameTarget = { e: BrainFacts.Exchange ->
            val urlMatches = base.isNotEmpty() && !base.contains("{") &&
                e.url.trim().trimEnd('/').startsWith(base, ignoreCase = true)
            val modelMatches = f.modelId.isNotBlank() && e.model == f.modelId
            if (base.isNotEmpty() || f.modelId.isNotBlank()) urlMatches || modelMatches else true
        }
        val latest = listOfNotNull(f.lastProbe, f.lastExchange)
            .filter(sameTarget)
            .maxByOrNull { it.at }
        val hardFailure = latest?.let { e ->
            when {
                !e.authorizationSent && e.code in 400..499 -> "the request went out without the key header"
                // #110: a 402 means every send is guaranteed to fail until the
                // account/model changes, so the header must not call it usable.
                e.code == 402 -> "HTTP 402: this account has no credit for model \"${e.model}\""
                e.code == 401 || e.code == 403 ->
                    "HTTP ${e.code}: the provider refused the key — paste a new key in Setup"
                e.code == 404 -> "HTTP 404: model \"${e.model}\" is not served there"
                // A model that was cut off at its output ceiling said nothing
                // this once but is alive: the screenshot of 2026-11-23 showed
                // finish_reason=length from a working model, and the old rule
                // closed the gate on it as "probably retired". Not a hard fact.
                e.code in 200..299 && !e.answered && CompletionText.finishReason(e.body) == "length" -> null
                e.code in 200..299 && !e.answered ->
                    "HTTP 200 with no text: model \"${e.model}\" is probably retired"
                else -> null
            }
        }

        val label = if (model.isBlank()) provider else "$model (cloud)"
        if (hardFailure != null) {
            return Resolved("cloud", label, hardFailure, usable = false, reason = hardFailure)
        }
        return Resolved("cloud", label, usable = true)
    }
}
