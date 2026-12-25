package host.vorv.tools

import com.google.gson.JsonObject
import host.vorv.data.dao.KnowledgeGraphDao
import host.vorv.data.entity.KnowledgeNodeEntity
import host.vorv.knowledge.KnowledgeGraph
import host.vorv.knowledge.KnowledgeWebMeaning
import host.vorv.knowledge.MeaningUnavailable
import kotlinx.coroutines.CancellationException

/**
 * v0.8.0 — memory_web: the agent reading its own non-linear brain
 * (owner spec, 2026-11-09: an agent that can inspect and extend its own
 * memory web).
 *
 * Actions:
 *  - stats  — node/edge counts, kind breakdown, top-salience nodes;
 *  - query  — meaning search first (nearness), with keyword fallback, each hit
 *             with its stored edges and meaning-near nodes;
 *  - node   — one full node by (short) id, with all edges touching it and its
 *             meaning-near nodes.
 *
 * Fail-closed honest errors, real output only, citation-backed per node
 * (type "memory", ref = node id) so a statement grounded in the web can
 * carry a tappable proof chip like every other evidence family.
 */
class MemoryWebTool(
    private val dao: KnowledgeGraphDao,
    /** Meaning index for seeding and relatedness. Null = word matching only. */
    private val meaning: KnowledgeWebMeaning? = null,
) : Tool {
    override val name = "memory_web"
    override val description =
        "Inspect your associative knowledge web (the graph memory that grows from every chat and task). " +
            "action=stats gives counts and top nodes; action=query searches by meaning and relation (near notes, " +
            "and notes linked through other notes), or set match='words' when the user asks for a certain word or phrase; " +
            "action=node returns one full node by its 8-char id with its associations. Use it to ground statements about what you know."

    override fun schema() = JsonObject().apply {
        addProperty("type", "object")
        add("properties", JsonObject().apply {
            add("action", JsonObject().apply {
                addProperty("type", "string")
                add("enum", com.google.gson.JsonArray().apply { add("stats"); add("query"); add("node") })
                addProperty("description", "What to do: 'stats', 'query', or 'node'.")
            })
            add("q", JsonObject().apply {
                addProperty("type", "string")
                addProperty("description", "For action=query: what the note means or relates to, or the exact word/phrase when match='words'.")
            })
            add("match", JsonObject().apply {
                addProperty("type", "string")
                addProperty("description", "For action=query: set to 'words' when the user asks for a certain word or phrase; matches only notes that literally contain it. Leave unset to search by meaning and relation.")
            })
            add("id", JsonObject().apply {
                addProperty("type", "string")
                addProperty("description", "For action=node: the 8-char node id shown in prompts and query output.")
            })
        })
        add("required", com.google.gson.JsonArray().apply { add("action") })
    }

    override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult {
        val t0 = System.currentTimeMillis()
        val action = input.get("action")?.takeIf { !it.isJsonNull }?.asString
            ?: return fail("missing action — use 'stats', 'query', or 'node'", t0)
        return when (action) {
            "stats" -> stats(t0)
            "query" -> {
                // A-199: a blank keyword is not a keyword. It reached LIKE
                // '%%' and returned the whole store as if it were a match.
                val q = input.get("q")?.takeIf { !it.isJsonNull }?.asString?.takeIf { it.isNotBlank() }
                    ?: return fail("action=query needs a 'q' keyword, and it must not be blank", t0)
                val match = input.get("match")?.takeIf { !it.isJsonNull }?.asString?.trim()?.lowercase().orEmpty()
                val wordsOnly = match == "words" || match == "word" || match == "phrase"
                query(q, wordsOnly, t0)
            }
            "node" -> {
                val id = input.get("id")?.takeIf { !it.isJsonNull }?.asString
                    ?: return fail("action=node needs an 'id'", t0)
                node(id, t0)
            }
            else -> fail("unknown action '$action' — use 'stats', 'query', or 'node'", t0)
        }
    }

    private fun fail(msg: String, t0: Long) =
        ToolResult(ok = false, output = "", error = msg, durationMs = System.currentTimeMillis() - t0)

    private suspend fun stats(t0: Long): ToolResult {
        val nodes = dao.nodeCount()
        val edges = dao.edgeCount()
        if (nodes == 0) {
            return ToolResult(
                ok = true,
                output = "Knowledge web is empty — 0 nodes, 0 edges. Nothing has been learned yet; " +
                    "it grows automatically from every chat message and task outcome.",
                durationMs = System.currentTimeMillis() - t0,
            )
        }
        val sb = StringBuilder()
        sb.appendLine("Knowledge web: $nodes node(s), $edges edge(s).")
        dao.countsByKind().forEach { sb.appendLine("  ${it.kind}: ${it.c}") }
        val operator = dao.operator()
        sb.appendLine(
            if (operator != null) "Operator: ${operator.name} (learned ${operator.learnedFrom})."
            else "Operator: not yet identified."
        )
        sb.appendLine("Top salience:")
        // #86: the query ranks the whole store; the old code sorted only the
        // newest 500 rows, so an older high-salience node could never appear.
        val top = dao.topBySalience(5)
        top.forEach { sb.appendLine("  ${it.id.take(8)} | ${it.kind} | ${it.topic} (salience ${"%.2f".format(it.salience)})") }
        return ToolResult(
            ok = true,
            output = sb.toString().trim(),
            durationMs = System.currentTimeMillis() - t0,
            // #87: "web" is not a node id, so the proof chip pointed at
            // nothing retrievable. Cite the real top node (null when every
            // node is forgotten, which is honest: there is nothing to open).
            citation = top.firstOrNull()?.let {
                Citation("memory", it.id, "knowledge web #${it.id.take(8)}")
            },
        )
    }

    private data class MeaningOutcome(
        val available: Boolean,
        val hits: List<Pair<KnowledgeNodeEntity, Float>>,
        val note: String?,
    )

    private suspend fun meaningSearch(q: String, limit: Int): MeaningOutcome {
        val index = meaning ?: return MeaningOutcome(false, emptyList(), null)
        return try {
            val all = dao.activeNodes()
            MeaningOutcome(true, index.searchNodes(q, all, limit), null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: MeaningUnavailable) {
            val reason = e.reason
            val note = when {
                reason.contains("no cloud key", ignoreCase = true) -> WORD_ONLY_NO_KEY
                reason.contains("setting is off", ignoreCase = true) ->
                    "(word matching: the find-by-meaning setting is off, so the web was searched by words only)"
                else -> WORD_ONLY_UNAVAILABLE
            }
            MeaningOutcome(false, emptyList(), note)
        } catch (_: Exception) {
            MeaningOutcome(false, emptyList(), WORD_ONLY_UNAVAILABLE)
        }
    }

    private suspend fun query(q: String, wordsOnly: Boolean, t0: Long): ToolResult {
        val outcome = if (wordsOnly) MeaningOutcome(false, emptyList(), null) else meaningSearch(q, limit = 10)
        val allNodes = Attempt.of("load active web nodes for query") { dao.activeNodes() }.orEmpty()
        val hits = LinkedHashMap<String, Pair<KnowledgeNodeEntity, Float?>>()
        if (wordsOnly) {
            allNodes
                .filter {
                    containsLiteralWordOrPhrase(q, it.topic) ||
                        containsLiteralWordOrPhrase(q, it.content)
                }
                .forEach { node -> hits[node.id] = node to null }
        } else {
            outcome.hits.forEach { (node, closeness) -> hits[node.id] = node to closeness }
            // Exact identifiers and word matches still have a direct path; they
            // fill the remaining slots, never push meaning matches out.
            Attempt.of("search the knowledge web by words") { dao.search(q, limit = 10) }
                .orEmpty()
                .forEach { node ->
                    if (node.id !in hits) hits[node.id] = node to null
                }
        }
        val list = hits.values.take(10)
        if (list.isEmpty()) {
            val body = if (wordsOnly) {
                "No knowledge-web nodes matched '$q' by word or phrase. " +
                    "The web only holds what chats and tasks actually taught."
            } else {
                "No knowledge-web nodes matched '$q'. The web only holds what chats and tasks actually taught."
            }
            val extra = outcome.note?.let { "\n$it" } ?: ""
            return ToolResult(
                ok = true,
                output = body + extra,
                durationMs = System.currentTimeMillis() - t0,
            )
        }
        val touching = dao.edgesTouching(list.map { it.first.id })
        val allEdges = Attempt.orDefault("load knowledge-web edges for relation paths", emptyList()) {
            dao.recentEdges(1000)
        }
        val graphEdges = allEdges.map {
            KnowledgeGraph.Edge(it.fromId, it.toId, it.relation, it.weight, ts = it.ts)
        }
        val nodeById = allNodes.associateBy { it.id }
        val sb = StringBuilder("Knowledge-web matches for '$q':")
        var nearNote: String? = outcome.note
        for ((h, closeness) in list) {
            sb.appendLine()
            val modeText = if (wordsOnly) {
                ", word/phrase match"
            } else {
                closeness?.let { ", meaning ${"%.2f".format(it)}" }.orEmpty()
            }
            sb.appendLine(
                "[${h.id.take(8)}] ${h.kind} | ${h.topic} " +
                    "(salience ${"%.2f".format(h.salience)}, used ${h.accessCount}x$modeText)",
            )
            sb.appendLine("  ${capWithMarker(h.content, 400)}")
            val edges = touching.filter { it.fromId == h.id || it.toId == h.id }
            val through = if (graphEdges.isNotEmpty()) {
                KnowledgeGraph.relationPaths(
                    listOf(h.id), graphEdges, maxHops = 2, now = System.currentTimeMillis(),
                )
                    .filter { it.viaIds.isNotEmpty() && it.nodeId != h.id && it.nodeId in nodeById }
                    .take(3)
            } else {
                emptyList()
            }
            val near = if (!wordsOnly && meaning != null) {
                try {
                    meaning.nearNodes(h.id, allNodes, limit = 3)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: MeaningUnavailable) {
                    if (nearNote == null) nearNote = wordOnlyNote(e.reason)
                    emptyList()
                } catch (_: Exception) {
                    if (nearNote == null) nearNote = WORD_ONLY_UNAVAILABLE
                    emptyList()
                }
            } else {
                emptyList()
            }
            if (edges.isNotEmpty() || through.isNotEmpty() || near.isNotEmpty()) {
                sb.appendLine("  associations:")
                edges.take(5).forEach {
                    val other = if (it.fromId == h.id) it.toId else it.fromId
                    sb.appendLine("    --${it.relation}(${"%.2f".format(it.weight)})--> [${other.take(8)}]")
                }
                through.forEach { p ->
                    val other = nodeById[p.nodeId]
                    sb.appendLine(
                        "    --through(${p.relations.joinToString(" → ")}, ${"%.2f".format(p.weight)}) " +
                            "via [${p.viaIds.joinToString(" → ") { it.take(8) }}]--> " +
                            "[${p.nodeId.take(8)}] ${other?.kind.orEmpty()} | ${other?.topic.orEmpty()}",
                    )
                }
                near.forEach { (other, closenessToHit) ->
                    sb.appendLine(
                        "    --near(${"%.2f".format(closenessToHit)})--> " +
                            "[${other.id.take(8)}] ${other.kind} | ${other.topic}",
                    )
                }
            }
        }
        nearNote?.let { sb.appendLine().appendLine(it) }
        return ToolResult(
            ok = true,
            output = sb.toString().trim(),
            durationMs = System.currentTimeMillis() - t0,
            citation = Citation("memory", list.first().first.id, "memory web #${list.first().first.id.take(8)}"),
        )
    }

    private fun wordOnlyNote(reason: String): String = when {
        reason.contains("no cloud key", ignoreCase = true) -> WORD_ONLY_NO_KEY
        reason.contains("setting is off", ignoreCase = true) ->
            "(word matching: the find-by-meaning setting is off, so the web was searched by words only)"
        else -> WORD_ONLY_UNAVAILABLE
    }

    private suspend fun node(id: String, t0: Long): ToolResult {
        val n = dao.nodeByShortId(id.trim())
            ?: return fail(
                "no knowledge-web node with id '$id' — list ids via action=query or action=stats",
                t0,
            )
        val touching = dao.edgesTouching(listOf(n.id))
        val activeNodes = Attempt.of("load active web nodes for relations") { dao.activeNodes() }.orEmpty()
        val allEdges = Attempt.orDefault("load knowledge-web edges for relation paths", emptyList()) {
            dao.recentEdges(1000)
        }
        val graphEdges = allEdges.map {
            KnowledgeGraph.Edge(it.fromId, it.toId, it.relation, it.weight, ts = it.ts)
        }
        val activeById = activeNodes.associateBy { it.id }
        val through = if (graphEdges.isNotEmpty()) {
            KnowledgeGraph.relationPaths(
                listOf(n.id), graphEdges, maxHops = 2, now = System.currentTimeMillis(),
            )
                .filter { it.viaIds.isNotEmpty() && it.nodeId != n.id && it.nodeId in activeById }
                .take(5)
        } else {
            emptyList()
        }
        val sb = StringBuilder()
        sb.appendLine("[${n.id.take(8)}] ${n.kind} | ${n.topic}")
        sb.appendLine(n.content)
        sb.appendLine("source=${n.source} salience=${"%.2f".format(n.salience)} used=${n.accessCount}x created=${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US).format(java.util.Date(n.ts))}")
        if (touching.isNotEmpty()) {
            sb.appendLine("associations (${touching.size}):")
            touching.take(10).forEach {
                val other = if (it.fromId == n.id) it.toId else it.fromId
                sb.appendLine("  --${it.relation}(${"%.2f".format(it.weight)})--> [${other.take(8)}]")
            }
        }
        if (through.isNotEmpty()) {
            sb.appendLine("related through other notes (${through.size}):")
            through.forEach { p ->
                val other = activeById[p.nodeId]
                sb.appendLine(
                    "  --through(${p.relations.joinToString(" → ")}, ${"%.2f".format(p.weight)}) " +
                        "via [${p.viaIds.joinToString(" → ") { it.take(8) }}]--> " +
                        "[${p.nodeId.take(8)}] ${other?.kind.orEmpty()} | ${other?.topic.orEmpty()}",
                )
            }
        }
        if (meaning != null) {
            try {
                val near = meaning.nearNodes(n.id, activeNodes, limit = 3)
                if (near.isNotEmpty()) {
                    sb.appendLine("near in meaning (${near.size}):")
                    near.forEach { (other, closeness) ->
                        sb.appendLine(
                            "  --near(${"%.2f".format(closeness)})--> " +
                                "[${other.id.take(8)}] ${other.kind} | ${other.topic}",
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: MeaningUnavailable) {
                sb.appendLine(wordOnlyNote(e.reason))
            } catch (_: Exception) {
                sb.appendLine(WORD_ONLY_UNAVAILABLE)
            }
        }
        return ToolResult(
            ok = true,
            output = sb.toString().trim(),
            durationMs = System.currentTimeMillis() - t0,
            citation = Citation("memory", n.id, "memory web #${n.id.take(8)}"),
        )
    }
}
