package host.vorv.healer

import host.vorv.project.Symbol
import host.vorv.project.SymbolExtractor

/**
 * #37: self_fix is approved for ONE class, but the prompt makes the model
 * rewrite the whole file. Every other top-level declaration in that file must
 * come back exactly as it was, or the patch ships code the owner never
 * approved. PatchVerifier only diffs the target class, so nothing else caught
 * this.
 *
 * The comparison is textual on purpose: the consent says "exactly these steps
 * and nothing else", and a byte-identical sibling is the only thing that makes
 * that sentence true for a sibling class's body.
 */
internal fun changedSiblingCode(original: String, fixed: String, targetSimple: String): List<String> {
    data class Block(val name: String, val start: Int, val end: Int)

    fun blocks(source: String): Pair<List<Block>, List<String>> {
        val lines = source.lines()
        val blocks = mutableListOf<Block>()
        for (s in SymbolExtractor.extract("source.kt", source)) {
            if (s.kind !in setOf(
                    Symbol.Kind.CLASS, Symbol.Kind.OBJECT,
                    Symbol.Kind.INTERFACE, Symbol.Kind.ENUM,
                )
            ) {
                continue
            }
            val decl = lines.getOrNull(s.startLine - 1) ?: continue
            // An indented declaration is nested in the previous one; its text
            // is already inside the parent's block and the parent may change
            // only when it is the approved target.
            if (decl.isBlank() || decl.first().isWhitespace()) continue
            var start = s.startLine - 1
            while (start > 0 && lines[start - 1].startsWith("@")) start--
            blocks += Block(s.name, start, s.endLine.coerceAtMost(lines.size))
        }
        return blocks to lines
    }

    fun outside(lines: List<String>, blocks: List<Block>): String {
        val covered = BooleanArray(lines.size)
        for (b in blocks) for (i in b.start until b.end) covered[i] = true
        return lines.indices.filter { !covered[it] }.joinToString("\n") { lines[it].trimEnd() }
    }

    fun text(lines: List<String>, block: Block): String =
        lines.subList(block.start, block.end).joinToString("\n") { it.trimEnd() }

    val (beforeBlocks, beforeLines) = blocks(original)
    val (afterBlocks, afterLines) = blocks(fixed)
    val before = beforeBlocks.associateBy { it.name }
    val after = afterBlocks.associateBy { it.name }
    val problems = mutableListOf<String>()

    for ((name, b) in before) {
        if (name == targetSimple) continue
        val a = after[name]
        if (a == null) {
            problems += "removed $name"
        } else if (text(afterLines, a) != text(beforeLines, b)) {
            problems += "changed $name"
        }
    }
    for (name in after.keys) {
        if (name != targetSimple && name !in before) problems += "added $name"
    }
    if (outside(beforeLines, beforeBlocks) != outside(afterLines, afterBlocks)) {
        problems += "changed code outside the classes"
    }
    return problems.sorted()
}
