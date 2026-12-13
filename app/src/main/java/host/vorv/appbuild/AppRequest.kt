package host.vorv.appbuild

/**
 * Whether one sentence asks Vorv to build an app.
 *
 * A deterministic test, not a model's opinion: a build verb and the word "app",
 * and not a question. It is deliberately narrow, because a false positive starts
 * a long job. The job's first step is the plan card, so the owner can still stop
 * it before anything is written.
 */
object AppRequest {

    private val VERB = Regex("""\b(build|make|create|write|code|develop)\b""", RegexOption.IGNORE_CASE)
    private val APP = Regex("""\b(app|application)\b""", RegexOption.IGNORE_CASE)

    fun isAppRequest(message: String): Boolean {
        val text = message.trim()
        if (text.isEmpty()) return false
        // A question is a question. "How do I build an app?" must not start a job.
        if (text.endsWith("?")) return false
        if (Regex("""^\s*(how|what|why|when|where|who|can|could|should|would|is|are|do|does)\b""",
                RegexOption.IGNORE_CASE).containsMatchIn(text)
        ) {
            return false
        }
        return VERB.containsMatchIn(text) && APP.containsMatchIn(text)
    }
}
