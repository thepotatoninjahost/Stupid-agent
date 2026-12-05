package host.vorv.healer

/**
 * #38: the local coder model fences Kotlin as "```kt" as often as "```kotlin",
 * and it often puts the closing fence on the same line as the last brace. The
 * old regex required "kotlin" (or no tag at all) AND a newline before the
 * closing fence, so a compilable patch was thrown away as "no code block".
 */
internal fun extractKotlinCode(response: String): String? {
    val fence = Regex("```([A-Za-z0-9_+.-]*)[ \\t]*\\r?\\n([\\s\\S]*?)(?:\\r?\\n)?```")
    val match = fence.find(response) ?: return null
    val language = match.groupValues[1].lowercase()
    if (language.isNotEmpty() && language != "kotlin" && language != "kt") return null
    return match.groupValues[2]
}
