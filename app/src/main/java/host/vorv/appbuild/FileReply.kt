package host.vorv.appbuild

/**
 * Splits one model reply into the files it carries.
 *
 * Slice 1 asked for one file per call, so a reply was one file. Slice 2 needs
 * several files in one answer: Kotlin, XML layouts, values and a manifest
 * fragment. The reply names each one:
 *
 *   === FILE: Screens.kt ===
 *   (content)
 *   === FILE: res/layout/activity_home.xml ===
 *   (content)
 *
 * Two rules keep this safe. Only paths the plan allowed are accepted, so a
 * reply cannot write outside the project or take over a scaffold file. And a
 * reply with no markers is still one file when the plan allowed exactly one:
 * every slice-1 reply keeps working.
 */
object FileReply {

    const val MARKER = "=== FILE:"

    data class Parsed(val files: Map<String, String>, val usedMarkers: Boolean)

    sealed interface Result {
        data class Ok(val parsed: Parsed) : Result
        data class Bad(val reason: String) : Result
    }

    fun parse(reply: String, allowed: Collection<String>): Result {
        val text = reply.trim()
        if (!text.contains(MARKER)) {
            if (allowed.size != 1) {
                return Result.Bad(
                    "the reply named no files; expected \"=== FILE: name ===\" lines for " +
                        allowed.joinToString(),
                )
            }
            val only = allowed.first()
            val body = stripFences(text)
            if (body.isBlank()) return Result.Bad("$only came back empty")
            return Result.Ok(Parsed(linkedMapOf(only to body), usedMarkers = false))
        }

        val files = linkedMapOf<String, String>()
        var current: String? = null
        val buffer = StringBuilder()

        fun flush() {
            val name = current ?: return
            files[name] = stripFences(buffer.toString())
        }

        for (line in text.lines()) {
            val trimmed = line.trim()
            if (trimmed.startsWith(MARKER)) {
                flush()
                buffer.clear()
                val name = trimmed.removePrefix(MARKER).trim().removeSuffix("===").trim()
                if (name.isEmpty()) return Result.Bad("a \"$MARKER\" line names no file")
                if (name !in allowed) {
                    return Result.Bad("\"$name\" is not in the plan; the plan allows ${allowed.joinToString()}")
                }
                if (name == current || files.containsKey(name)) return Result.Bad("$name appears twice in one reply")
                current = name
            } else if (current == null) {
                if (trimmed.isNotEmpty()) {
                    return Result.Bad("there is text before the first \"$MARKER\" line, so it belongs to no file")
                }
            } else {
                buffer.appendLine(line)
            }
        }
        flush()

        for ((name, content) in files) {
            if (content.isBlank()) return Result.Bad("$name came back empty")
        }
        return Result.Ok(Parsed(files, usedMarkers = true))
    }

    /** Cuts a markdown fence the model wrapped around a file. */
    fun stripFences(raw: String): String {
        var text = raw.trim()
        if (text.startsWith("```")) {
            text = text.removePrefix("```")
            text = text.substringAfter('\n', "")
            if (text.trimEnd().endsWith("```")) text = text.trimEnd().removeSuffix("```")
        }
        return text.trim()
    }
}
