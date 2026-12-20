package host.vorv.kernel

import host.vorv.knowledge.KnowledgeGraph

/**
 * v0.8.0 — weaves the activated knowledge-web subgraph into the task
 * prompt (owner spec, 2026-11-09: "memory and knowledge web type brain and
 * thought process").
 *
 * Pure, unit-tested, and HONEST about what it is: the section is labeled
 * associative memory, every node carries its short id so the model can
 * cite it or pull the full text via memory_recall / memory_web, and the
 * header states the operative rules — single operator, cite-or-refuse.
 *
 * Budgets follow the engine split used by ConversationPrompt: the local
 * engine's 4096-token window gets a small web, cloud gets a wider one.
 */
object KnowledgePrompt {

    /**
     * @param operatorName null when no operator identity has been learned.
     * @return "" when nothing is active — no section, zero wasted tokens.
     */
    fun section(
        activation: KnowledgeGraph.Activation,
        operatorName: String?,
        localEngine: Boolean,
    ): String {
        // Prompt filter only: a stored question is never a fact, and a lesson
        // node repeats the task prompt. Lesson rows stay saved and active in
        // the web (they are written after every task as before); they are
        // just not woken into this prompt.
        val visible = activation.nodes.filter { n ->
            n.kind != "lesson" &&
                !host.vorv.knowledge.MemoryCorrections.looksLikeQuestion(n.content)
        }
        if (visible.isEmpty()) return ""

        val nodeBudget = if (localEngine) 6 else 12
        val charBudget = if (localEngine) 550 else 1600
        val maxNodeChars = if (localEngine) 90 else 160

        fun bodyOf(n: KnowledgeGraph.Node): String {
            val content = n.content.replace("\n", " ")
            return if (content.length > maxNodeChars) content.take(maxNodeChars) + "…(truncated)"
            else content
        }

        val keptLines = mutableListOf<String>()
        var used = 0
        for (n in visible) {
            if (keptLines.size >= nodeBudget) break
            val body = bodyOf(n)
            // Plain sentence, never "topic: content": a topic label must not
            // read as the answer (a label like "kayak" beside the real fact).
            val line = "- ${n.id.take(8)} | ${n.kind} | $body"
            if (keptLines.isNotEmpty() && used + line.length > charBudget) break
            used += line.length
            keptLines.add(line)
        }
        val omitted = visible.size - keptLines.size

        val sb = StringBuilder()
        sb.appendLine("[Knowledge web — associative memory, auto-learned; NOT a linear history]")
        sb.appendLine(
            if (operatorName != null) {
                "Single operator: $operatorName. You serve this operator only. " +
                    "Honesty rules are absolute: cite evidence or say you don't know."
            } else {
                "You have exactly one operator (this device's owner); their name is not yet learned. " +
                    "Honesty rules are absolute: cite evidence or say you don't know."
            }
        )
        // Spell out the citation type and the verification step: the app's
        // citation gate accepts a memory citation only when a memory tool
        // returned that id in this task. "cite by id" alone made the model
        // type [cite:memory_web:<id>] straight from the prompt and the app
        // marked a true answer [uncited].
        sb.appendLine("Nodes (id | kind | content; call memory_recall id=<id> to verify, then cite as [cite:memory:<id>]):")
        keptLines.forEach { sb.appendLine(it) }
        if (omitted > 0) sb.appendLine("…($omitted node(s) omitted for budget)")

        val visibleIds = visible.mapTo(HashSet()) { it.id }
        val shownEdges = activation.edges.filter { it.from in visibleIds && it.to in visibleIds }
        if (shownEdges.isNotEmpty()) {
            sb.appendLine("Associations:")
            for (e in shownEdges.take(6)) {
                sb.appendLine("  ${e.from.take(8)} --${e.relation}(${"%.2f".format(e.weight)})--> ${e.to.take(8)}")
            }
        }
        // Recombination across unrelated notes: real notes, side by side,
        // never a fabricated sentence. The model may combine them in thought;
        // it must not report the pairing as a factual link.
        if (activation.recombinations.isNotEmpty()) {
            sb.appendLine("Recombination (unrelated notes held together for a new idea, not a factual link):")
            for (r in activation.recombinations.take(if (localEngine) 2 else 3)) {
                sb.appendLine(
                    "  ${r.a.id.take(8)} + ${r.b.id.take(8)} | ${bodyOf(r.a)} + ${bodyOf(r.b)}",
                )
            }
        }
        return sb.toString().trim()
    }
}
