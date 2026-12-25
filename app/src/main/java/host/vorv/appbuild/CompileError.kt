package host.vorv.appbuild

/**
 * Turns compiler text into the one thing a repair needs: file, line, message.
 *
 * Both compilers this app can run print in their own shape:
 *
 *   Kotlin: `e: file:///data/.../Screens.kt:12:5: unresolved reference: Text`
 *   javac:  `/data/.../Screens.java:12: error: cannot find symbol`
 *
 * Nothing here guesses. A line that does not match is ignored, and when no
 * diagnostic names a file the job stops and asks instead of editing a file at
 * random.
 */
object CompileError {

    data class Diagnostic(val file: String, val line: Int, val message: String) {
        val name: String get() = file.substringAfterLast('/').substringAfterLast('\\')
    }

    // kotlinc prints two shapes for the same diagnostic, depending on the
    // invocation: `e: file:///…/Screens.kt:4:5: error: …` and a bare
    // `/…/Screens.kt:4:17: error: …`. The old pattern required the first (and
    // its javac fallback accepted only .java), so every .kt error was invisible
    // and the repair step had nothing to fix.
    private val KOTLIN = Regex(
        """^(?:e:\s*|error:\s*)?(?:file://)?(.+?\.(?:kt|java)):(\d+)(?::\d+)?:\s*(.+)$""",
    )
    private val JAVAC = Regex(
        """^(.+?\.java):(\d+):\s*(?:error:\s*)?(.+)$""",
    )

    fun parse(output: String): List<Diagnostic> {
        val out = mutableListOf<Diagnostic>()
        val lines = output.lines()
        var i = 0
        while (i < lines.size) {
            val raw = lines[i]
            val line = raw.trim()
            i++
            if (line.isEmpty()) continue
            // Order 11: kotlinc prints "w: file:///x/Main.kt:164: warning: ...".
            // The KOTLIN pattern read the "w: " as part of the path, so a
            // deprecation warning was taken for the compile error and the
            // model was asked to repair a warning.
            if (line.startsWith("w:") || line.startsWith("warning:") || line.startsWith("info:")) continue
            val match = KOTLIN.find(line) ?: JAVAC.find(line) ?: continue
            val path = match.groupValues[1].trim().removePrefix("file:")
            val number = match.groupValues[2].toIntOrNull() ?: continue
            var message = match.groupValues[3].trim()
            if (path.isEmpty() || message.isEmpty()) continue
            // Order 11: kotlinc puts the missing members of an anonymous
            // object on the indented lines after the header. Without them the
            // model only saw "does not implement abstract members:" and could
            // not know which member to implement.
            val extra = mutableListOf<String>()
            while (i < lines.size && extra.size < 4) {
                val next = lines[i]
                val trimmed = next.trim()
                if (trimmed.isEmpty()) break
                if (KOTLIN.matches(trimmed) || JAVAC.matches(trimmed)) break
                if (!next.first().isWhitespace()) break
                extra += trimmed.take(160)
                i++
            }
            if (extra.isNotEmpty()) message = (message + " " + extra.joinToString(" ")).take(600)
            out += Diagnostic(path, number, message.take(600))
        }
        return out
    }

    /** The first diagnostic about one of [files], matched by file name. */
    fun first(output: String, files: Collection<String>): Diagnostic? =
        parse(output).firstOrNull { diag ->
            files.any { name ->
                diag.file == name || diag.file.endsWith("/$name") || diag.file.endsWith("\\$name")
            }
        }

    /**
     * The repair request. It carries the current file and the exact line, so the
     * model fixes what the compiler saw instead of rewriting the whole project
     * from its memory of it.
     */
    fun repairPrompt(diagnostic: Diagnostic, fileName: String, source: String): String =
        repairPrompt(fileName, diagnostic.line, diagnostic.message, source)

    /**
     * The repair request for any file, with or without a line number. A layout
     * failure has no line (the XML parser reports an element, not a row), so
     * the message alone is what the model gets.
     */
    fun repairPrompt(fileName: String, line: Int?, message: String, source: String): String = buildString {
        appendLine("Your file $fileName did not compile.")
        if (line != null && line > 0) {
            appendLine("Line $line, compiler said: $message")
        } else {
            appendLine("The build said: $message")
        }
        appendLine()
        appendLine("Here is the file as it is now (the line numbers are the file's own):")
        val fence = if (fileName.endsWith(".xml")) "xml" else "kotlin"
        appendLine("```$fence")
        source.lineSequence().forEachIndexed { i, text -> appendLine("${i + 1}: $text") }
        appendLine("```")
        appendLine()
        appendLine("Return the COMPLETE corrected $fileName and nothing else. No explanation, no markdown fence.")
        if (fileName.endsWith(".xml")) {
            appendLine("Output only the complete XML file, starting with <?xml version=\"1.0\" encoding=\"utf-8\"?>. Do not write analysis or notes.")
        } else {
            appendLine("Output only code that starts with package host.vorv.app. Do not write analysis, plans or comments about the fix.")
        }
    }
}
