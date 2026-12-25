package host.vorv.appbuild

/**
 * Whether one sentence clearly asks Vorv to build an app.
 *
 * A deterministic test, not a model's opinion: the request starts with an
 * imperative build verb and names an app/application as its object (not a
 * possessive such as "this app's code"). It is deliberately narrow, because a
 * false positive takes a message away from the kernel and starts a long job.
 * The job's first step is the plan card, so the owner can still stop it before
 * anything is written.
 */
object AppRequest {

    /**
     * Imperative build request with the app as its object. Determiners and a
     * few describing words may sit between the verb and the noun ("build me a
     * calculator app", "make an android app"); a request that starts with
     * another verb ("read this app's code") or has the app in a later clause
     * ("build the project in the folder") does not match.
     */
    private val IMPERATIVE_APP_REQUEST = Regex(
        """^\s*(?:(?:please|vorv)[,\s]+)*""" +
            """(?:build|make|create|write|code|develop)\b\s+""" +
            """(?:(?:me|us|a|an|the|my|our|your|new|simple|small|basic|""" +
            """android|mobile|phone|full|whole|complete|working|functional)\s+){0,6}""" +
            """(?:[A-Za-z0-9][A-Za-z0-9'-]*\s+){0,2}""" +
            """(?:app|application)\b(?!['’]s)""",
        RegexOption.IGNORE_CASE,
    )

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
        return IMPERATIVE_APP_REQUEST.containsMatchIn(text)
    }
}
