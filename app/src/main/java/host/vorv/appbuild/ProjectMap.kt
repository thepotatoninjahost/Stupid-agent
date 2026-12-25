package host.vorv.appbuild

import host.vorv.project.Symbol
import host.vorv.project.SymbolExtractor
import java.security.MessageDigest

/**
 * A small map of a project, built from its bytes by app code.
 *
 * It answers three questions the model cannot answer from its own imagination:
 * which files exist, what each file declares, and **who mentions** those
 * declarations. The last one is what makes a change safe: if file B mentions a
 * type that file A declares, changing A can break B, and the model is told so
 * before it writes.
 *
 * Honesty: references are matched by name in the text. This is NOT a type
 * checker and not a call graph; a name inside a comment or a string counts.
 * The output says that in its first line, so the model cannot read it as more.
 *
 * Size: the map is capped in characters (four per token, the app's usual
 * estimate). A cut map says it was cut. The cache is keyed by a SHA-256 of every
 * path and every byte, so an edited file always rebuilds it.
 */
object ProjectMap {

    /** 2,000 tokens at the app's four-characters-per-token estimate. */
    const val DEFAULT_BUDGET_CHARS = 8_000

    data class Source(val path: String, val text: String)

    private data class Entry(val key: String, val budget: Int, val map: String)

    @Volatile
    private var cached: Entry? = null

    /** Cached per content and budget: a job asks for this once per file round. */
    fun map(files: List<Source>, budgetChars: Int = DEFAULT_BUDGET_CHARS): String {
        val key = fingerprint(files)
        cached?.let { if (it.key == key && it.budget == budgetChars) return it.map }
        val text = build(files, budgetChars)
        cached = Entry(key, budgetChars, text)
        return text
    }

    fun build(files: List<Source>, budgetChars: Int = DEFAULT_BUDGET_CHARS): String {
        if (files.isEmpty()) return "NAME-LEVEL MAP — no source files yet."
        val ordered = files.sortedBy { it.path }
        val declarations = ordered.associate { it.path to typeNames(it) }
        val mentioners = mutableMapOf<String, MutableList<String>>()
        for ((path, names) in declarations) {
            for (name in names) {
                if (name.length < 3) continue
                val pattern = Regex("""\b${Regex.escape(name)}\b""")
                for (other in ordered) {
                    if (other.path == path) continue
                    if (pattern.containsMatchIn(other.text)) {
                        mentioners.getOrPut(name) { mutableListOf() }.add(other.path)
                    }
                }
            }
        }
        val note = "…(map cut at $budgetChars chars — ask for one file by name)"
        val room = (budgetChars - note.length - 1).coerceAtLeast(0)
        val sb = StringBuilder()
        fun section(line: String): Boolean {
            if (sb.length + line.length + 1 > room) return false
            sb.append(line).append('\n')
            return true
        }

        if (!section("NAME-LEVEL MAP — references are text matches, not type-checked.")) return note
        if (!section("FILES ${ordered.size}")) return cut(sb, note)
        for (file in ordered) {
            val names = declarations[file.path].orEmpty()
            val body = names.take(8).joinToString(", ")
            val line = "  ${file.path} (${file.text.count { it == '\n' } + 1} lines): " +
                if (body.isEmpty()) "no type declared" else body
            if (!section(line)) return cut(sb, note)
        }

        if (!section("WHO MENTIONS WHAT")) return cut(sb, note)
        val sortedMentions = mentioners.entries.sortedBy { it.key }
        if (sortedMentions.isEmpty()) {
            if (!section("  nobody mentions another file's types yet")) return cut(sb, note)
        } else {
            for ((name, who) in sortedMentions) {
                val line = "  $name <- " + who.sorted().joinToString(", ")
                if (!section(line)) return cut(sb, note)
            }
        }

        if (!section("IF A FILE CHANGES, THESE MAY BREAK")) return cut(sb, note)
        var impactLines = 0
        for (file in ordered) {
            val breaks = linkedSetOf<String>()
            for (name in declarations[file.path].orEmpty()) {
                mentioners[name]?.let { breaks.addAll(it) }
            }
            if (breaks.isEmpty()) continue
            val line = "  ${file.path} -> " + breaks.sorted().take(6).joinToString(", ")
            if (!section(line)) return cut(sb, note)
            impactLines++
        }
        if (impactLines == 0) {
            if (!section("  no file depends on another by name")) return cut(sb, note)
        }
        return sb.toString().trimEnd()
    }

    private fun cut(sb: StringBuilder, note: String): String = sb.toString().trimEnd() + "\n" + note

    private fun typeNames(file: Source): List<String> =
        SymbolExtractor.extract(file.path, file.text)
            .filter {
                it.kind == Symbol.Kind.CLASS ||
                    it.kind == Symbol.Kind.OBJECT ||
                    it.kind == Symbol.Kind.INTERFACE ||
                    it.kind == Symbol.Kind.ENUM
            }
            .map { it.name }
            .distinct()

    private fun fingerprint(files: List<Source>): String {
        val md = MessageDigest.getInstance("SHA-256")
        for (file in files.sortedBy { it.path }) {
            md.update(file.path.toByteArray())
            md.update(0)
            md.update(file.text.toByteArray())
            md.update(0)
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
