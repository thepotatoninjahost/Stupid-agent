package host.vorv.appbuild

/**
 * The one card the owner reads while an app is built, and after it.
 *
 * Five lines, in the order the job ran: what Vorv read, what it planned, what it
 * wrote, what it built (real bytes and sha256), and what it tested. A line is
 * filled only from a real result; an empty line says "not yet", never a guess.
 *
 * "checked in one run" is printed whenever the app was opened and tapped
 * through once. Slice 1 has no relaunch step, so it cannot claim more than that.
 */
data class AppBuildCard(
    val read: String = "",
    val plan: String = "",
    val wrote: String = "",
    val built: String = "",
    val tested: String = "",
    val note: String = "",
    /** The job's steps, in order, with the one running now and what each did. */
    val steps: List<JobStep> = emptyList(),
) {
    fun lines(): List<Pair<String, String>> = listOf(
        "Read" to (read.ifBlank { "not yet" }),
        "Plan" to (plan.ifBlank { "not yet" }),
        "Wrote" to (wrote.ifBlank { "not yet" }),
        "Built" to (built.ifBlank { "not yet" }),
        "Tested" to (tested.ifBlank { "not yet" }),
    )

    fun isRunning(): Boolean = built.isBlank() || tested.isBlank()

    /** The chat message he reads: the five lines, then the honest note. */
    fun summary(): String = buildString {
        appendLine("App build")
        this@AppBuildCard.lines().forEach { (label, value) -> appendLine("$label: $value") }
        if (steps.isNotEmpty()) {
            appendLine("Steps:")
            steps.forEach { appendLine("  " + it.line()) }
        }
        if (note.isNotBlank()) appendLine(note)
    }.trimEnd()

    companion object {
        const val ONE_RUN = "checked in one run"

        fun builtLine(bytes: Long, sha256: String): String =
            "app.apk, $bytes bytes, sha256 ${sha256.take(16)}…"

        fun testedLine(passed: Int, total: Int, packageName: String): String = when {
            total <= 0 -> "not tested: no steps ran"
            passed == total -> "$passed of $total steps passed on $packageName · $ONE_RUN"
            else -> "$passed of $total steps passed on $packageName — the rest failed"
        }

        fun wroteLine(written: Int, planned: Int): String = "$written of $planned files written"
    }
}
