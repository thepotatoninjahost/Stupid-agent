package host.vorv.tools

/**
 * One honest sentence about why a tool failed.
 *
 * The phone showed "web_search failed: browser_automate failed: null". That
 * is the worst possible failure report: it names a tool, names another tool,
 * and says NOTHING about the cause. The cause was there — an exception with a
 * message — but the message was interpolated raw, and `e.message` is null for
 * plenty of exceptions (an `IllegalStateException` built without a message,
 * a `NullPointerException`, a bare `IOException`).
 *
 * So every failure reason goes through here:
 *  - the exception TYPE is always named (it is never null), and
 *  - the message is used when it has one, and
 *  - the result NEVER ends in ": null".
 */
object FailureReason {

    /**
     * The reason an exception gives, in one line, never null.
     *
     * "IllegalStateException: the search page did not load" when there is a
     * message; "NullPointerException" when there is not.
     */
    fun of(e: Throwable): String {
        val type = e.javaClass.simpleName.ifBlank { "Failure" }
        val message = e.message?.trim().orEmpty()
        return if (message.isBlank()) type else "$type: $message"
    }

    /**
     * The exception's own message, or the exception's TYPE when it has none.
     *
     * This is the form a TOOL's own failure carries, because the message the
     * tool wrote is what the owner and the model need to read; the type is
     * only there to stand in for the message when there is none. `e.message`
     * alone used to be stored raw, so an exception without a message became
     * the string "null" — the worst possible failure report.
     */
    fun detail(e: Throwable): String {
        val message = e.message?.trim().orEmpty()
        if (message.isNotEmpty()) return message
        return e.javaClass.simpleName.ifBlank { "Failure" }
    }

    /**
     * The full failure sentence for a tool: "<tool> failed: <reason>".
     *
     * The tool name is given by the caller so the sentence says WHICH tool
     * failed, and the reason always says something the owner can act on.
     */
    fun sentence(tool: String, e: Throwable): String =
        "$tool failed: ${of(e)}"
}
