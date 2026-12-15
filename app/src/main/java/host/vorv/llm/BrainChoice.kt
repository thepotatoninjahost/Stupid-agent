package host.vorv.llm

/**
 * One resolution point for "which brain answers this message".
 *
 * 0.9.13 fixed the three-input case (mode, key, download). The screenshots of
 * 2026-11-17 showed the remaining hole: the header was rendered from *prefs*
 * while the send gate judged something else, so a custom model with no key was
 * labelled "NVIDIA: Nemotron 3 Ultra (cloud)" and every message came back
 * "I have no brain to think with yet". Header and gate now come from
 * [resolve], which reads [BrainFacts] — the same values the HTTP path uses.
 */
object BrainChoice {

    /** A brain, named, with the single sentence explaining it. */
    data class Resolved(
        /** "local" or "cloud" — what the send path will use. */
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

    fun resolve(f: BrainFacts): Resolved {
        val local = localBrain(f)
        val cloud = cloudBrain(f)

        if (f.llmMode == "local") {
            return if (f.localDownloaded) local
            else local.copy(
                usable = false,
                reason = "${f.localModelName.ifBlank { "The on-phone coder" }} is not downloaded yet — " +
                    "Setup → download it, or choose the cloud.",
            )
        }

        // Cloud chosen. A cloud brain that cannot answer never hides an
        // on-phone one that can.
        if (cloud.usable) return cloud
        if (f.localDownloaded) {
            return local.copy(
                notice = cloud.reason?.let { "cloud: $it — running on the on-phone coder" }
                    ?: "no cloud key — running on the on-phone coder",
            )
        }
        // Nothing can answer. The notice names the real cause (missing key,
        // unreadable store, refused key) instead of guessing "no key".
        return Resolved(
            mode = "cloud",
            label = "No brain yet",
            notice = (cloud.notice ?: cloud.reason ?: "no cloud brain is configured") +
                "; no on-phone coder is downloaded either",
            usable = false,
            reason = cloud.reason,
        )
    }

    /**
     * The one plain line Setup's LLM Engine area shows. Built from the same
     * [Resolved] and display label as the Chat header, so Setup and the header
     * cannot name different models.
     */
    fun setupSummary(
        f: BrainFacts,
        r: Resolved,
        displayLabel: String,
        autoFallback: Boolean,
    ): String {
        val provider = f.providerLabel.ifBlank { f.providerId.ifBlank { "the cloud" } }
        return when {
            r.mode == "local" && r.usable -> buildString {
                append("Active: ").append(displayLabel)
                append(" via GenieX. No network, no key. ")
                append("Tool calls are parsed from the model's chat template.")
                if (f.llmMode != "local") r.notice?.let { append(" ").append(it).append(".") }
            }
            r.mode == "local" ->
                "No model can answer yet: ${r.reason ?: "the on-phone coder is not downloaded yet."}"
            r.usable -> buildString {
                append("Active: ").append(displayLabel).append(" on ").append(provider)
                append(" with native function calling.")
                if (autoFallback && f.localDownloaded) {
                    append(" If the cloud fails mid-task, the offline engine finishes the job.")
                }
            }
            else -> "No model can answer yet: " +
                (r.reason ?: r.notice ?: "no cloud model is configured")
        }
    }

    private fun localBrain(f: BrainFacts): Resolved {
        val name = f.localModelName.ifBlank { f.localModelId.ifBlank { "on-phone coder" } }
        val unit = f.localComputeUnit?.let { ", $it" } ?: ""
        return Resolved(
            mode = "local",
            label = "$name (on-phone, offline$unit)",
            usable = f.localDownloaded,
        )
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

    // ---- The 0.9.13 three-input API, kept so existing callers and tests hold.

    fun mode(llmMode: String, hasApiKey: Boolean, localModelReady: Boolean): String = when {
        llmMode == "local" -> "local"
        hasApiKey -> "cloud"
        localModelReady -> "local"
        else -> "cloud"
    }

    fun usable(llmMode: String, hasApiKey: Boolean, localModelReady: Boolean): Boolean =
        if (mode(llmMode, hasApiKey, localModelReady) == "local") localModelReady else hasApiKey

    fun notice(llmMode: String, hasApiKey: Boolean, localModelReady: Boolean): String? = when {
        llmMode == "cloud" && !hasApiKey && localModelReady ->
            "no cloud key — running on the on-phone coder"
        llmMode == "cloud" && !hasApiKey && !localModelReady -> null
        else -> null
    }
}
