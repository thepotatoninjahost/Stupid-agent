package host.vorv.tools

import com.google.gson.JsonObject
import host.vorv.data.VorvDatabase
import host.vorv.data.entity.KnowledgeEntry
import host.vorv.data.entity.KnowledgeNodeEntity
import host.vorv.knowledge.MemoryCorrections
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.isActive

/**
 * memory_write - persist a fact for future sessions.
 *
 * A written note is stored in Room and, when the "Find my notes by meaning"
 * setting is on, added to the meaning index right away (docs/RULES.md: memory
 * is found by meaning, not only by shared words). FTS4 + LIKE words remain
 * as a fallback for exact identifiers and for when no model key is present.
 */
class MemoryWriteTool(
    private val db: VorvDatabase,
    /** Meaning index: the note is added as it is written. Null = words only. */
    private val meaning: host.vorv.knowledge.MeaningRecall? = null,
    /** The "Find my notes by meaning" setting. */
    private val meaningEnabled: suspend () -> Boolean = { meaning != null },
    /** Meaning links for the knowledge web: nearness and recombination. */
    private val webMeaning: host.vorv.knowledge.KnowledgeWebMeaning? = null,
) : Tool {
    override val name = "memory_write"
    override val description = "Persist a fact or lesson to long-term memory. Use when you learn something the user said, or you discovered something worth keeping."

    override fun schema() = JsonObject().apply {
        addProperty("type", "object")
        add("properties", JsonObject().apply {
            add("topic", JsonObject().apply {
                addProperty("type", "string")
                addProperty("description", "Short topic label, e.g. 'user-preferences-testing'")
            })
            add("content", JsonObject().apply {
                addProperty("type", "string")
                addProperty("description", "The fact to remember, as a full sentence.")
            })
            add("supersedes", JsonObject().apply {
                addProperty("type", "string")
                addProperty(
                    "description",
                    "Optional id of the memory this fact replaces. The old row is kept for history but no longer answers recall.",
                )
            })
        })
        add("required", com.google.gson.JsonArray().apply { add("topic"); add("content") })
    }

    override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult {
        val t0 = System.currentTimeMillis()
        val topic = input.get("topic")?.asString ?: return ToolResult(ok = false, output = "", error = "missing topic", durationMs = System.currentTimeMillis() - t0)
        val content = input.get("content")?.asString ?: return ToolResult(ok = false, output = "", error = "missing content", durationMs = System.currentTimeMillis() - t0)

        // Generate the ID up-front and set citationRef before insert (audit H-9).
        // The v0.5.x code inserted, then tried to FIND the row again via
        // searchLike(topic, 1) — a substring query that could match a DIFFERENT
        // row (e.g. topic "cat" matching "category") and update the wrong
        // citationRef. The row's own id is known before insert; no lookup needed.
        val id = java.util.UUID.randomUUID().toString()
        val entry = KnowledgeEntry(
            id = id,
            topic = topic,
            content = content,
            source = "memory_write",
            citationType = "memory",
            citationRef = id,
            confidence = 0.9f,
            supersedesId = input.get("supersedes")
                ?.takeIf { !it.isJsonNull }
                ?.asString
                ?.takeIf { it.isNotBlank() },
        )
        db.knowledgeDao().upsert(entry)
        // The knowledge web is what the chat prompt shows; the flat table alone
        // was invisible to the model, so a taught fact could not be answered
        // without a memory_recall call. Mirror the note into the web under the
        // SAME id: the prompt shows it, and memory_recall(id=...) or a citation
        // resolves to the real flat row. A web failure never fails the write.
        var mirrored: KnowledgeNodeEntity? = null
        runCatching {
            val graph = db.knowledgeGraphDao()
            val dup = (graph.search(topic, 50) + graph.recentNodes(200)).any {
                it.kind == "fact" && it.topic == topic && it.content == content
            }
            if (!dup) {
                val node = KnowledgeNodeEntity(
                    id = id,
                    kind = "fact",
                    topic = topic,
                    content = content,
                    source = "memory_write",
                    citationType = "memory",
                    citationRef = id,
                    salience = 0.9f,
                    accessCount = 0,
                    lastAccessedAt = System.currentTimeMillis(),
                )
                graph.upsertNode(node)
                mirrored = node
            }
        }
        // Association by nearness: link the new web node by meaning when the
        // meaning index can run. Failure never fails the write; a later prompt
        // or query catches the vectors up.
        mirrored?.let { node ->
            try {
                webMeaning?.linkNode(node)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Stored; the next query catches the node up.
            }
        }
        // docs/RULES.md: a note must be findable by meaning, so it joins the
        // meaning index when it is written (one request). A cloud failure is
        // NOT a write failure: the note is stored, and the next lookup catches
        // it up in one batch. Cancellation still propagates.
        if (meaning != null && Attempt.of("reading the meaning setting") { meaningEnabled() } == true) {
            try {
                meaning.index(listOf(entry))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Stored; the lookup's catch-up retries it.
            }
        }
        return ToolResult(
            ok = true,
            output = "Stored memory: '$topic' (id=$id)",
            durationMs = System.currentTimeMillis() - t0,
            citation = Citation("memory", id, "memory #${id.take(8)}"),
        )
    }
}

/**
 * Turns arbitrary user text into a MATCH expression FTS4 cannot choke on.
 *
 * Each word becomes a quoted literal with the prefix marker inside the quotes
 * (`"term*"`), joined by spaces — implicit AND, and no operator a user can
 * reach (quotes are kept, and AND/OR/NOT/NEAR only count as operators when
 * unquoted). The marker must be inside: FTS4 reads `"term"*` as the exact
 * phrase `term` and silently ignores the trailing `*`, so the first version of
 * this function never prefix-matched at all. Words are capped so a pasted
 * paragraph cannot become a 500-term query. Returns null when nothing
 * searchable is left.
 */
internal fun ftsQuery(raw: String, maxTerms: Int = 8): String? =
    raw.split(Regex("[^\\p{L}\\p{N}_]+"))
        .filter { it.isNotEmpty() }
        .take(maxTerms)
        .joinToString(" ") { "\"$it*\"" }
        .ifEmpty { null }

/**
 * The partial-match tier's candidate query: the same quoting, joined by OR.
 *
 * Each term is the stem [host.vorv.knowledge.MemoryLooseMatch] compares with,
 * so "dependency" reaches a row that says "depends". Every term is still a
 * quoted literal, so nothing the user types can become an FTS operator. The
 * OR runs in the index instead of scanning the newest N rows, which is what
 * the first version of this fallback did: a partial match older than the
 * window was unreachable.
 */
internal fun ftsOrQuery(raw: String, maxTerms: Int = 8): String? =
    host.vorv.knowledge.KnowledgeGraph.tokenize(raw)
        .map { host.vorv.knowledge.MemoryLooseMatch.stem(it) }
        .distinct()
        .take(maxTerms)
        .joinToString(" OR ") { "\"$it*\"" }
        .ifEmpty { null }

/**
 * True when [text] contains [query] as a whole word or a literal phrase, in
 * order. Used only when the operator asks for a certain word or phrase; the
 * default path finds by meaning and relation instead.
 */
internal fun containsLiteralWordOrPhrase(query: String, text: String): Boolean {
    val phrase = query.trim().trim('"', '\'').trim()
    if (phrase.isEmpty()) return false
    val q = Regex("\\s+").replace(phrase, " ")
    val t = Regex("\\s+").replace(text, " ")
    val pattern = Regex(
        "(?<![\\p{L}\\p{N}_])" + Regex.escape(q) + "(?![\\p{L}\\p{N}_])",
        RegexOption.IGNORE_CASE,
    )
    return pattern.containsMatchIn(t)
}

internal const val MAX_RECALL_RESULTS = 50

/**
 * The one plain line the owner reads when meaning search could not run
 * (docs/RULES.md: recall must fall back to words and SAY so).
 */
internal const val WORD_ONLY_NO_KEY =
    "(word matching: no cloud key is saved, so your notes were searched by words only)"

// In the app the embedder is always present, so a missing key arrives here as
// an unavailability. The line names both causes rather than guessing which one,
// and is true either way.
internal const val WORD_ONLY_UNAVAILABLE =
    "(word matching: the meaning search could not run — no cloud key, or the " +
        "cloud is out of reach — so your notes were searched by words only)"

/** #85: one clamp for the model-supplied recall limit. */
internal fun recallLimit(requested: Int?): Int =
    (requested ?: 5).coerceIn(1, MAX_RECALL_RESULTS)

/**
 * memory_recall - find long-term memories by meaning and by keyword (FTS4 +
 * LIKE fallback), or fetch one memory in full by id.
 */
class MemoryRecallTool(
    private val db: VorvDatabase,
    /** Meaning index. Null means there is no cloud key to build one. */
    private val meaning: host.vorv.knowledge.MeaningRecall? = null,
    /** The "Find my notes by meaning" setting. Tests default to words only. */
    private val meaningEnabled: suspend () -> Boolean = { meaning != null },
) : Tool {
    /** The most rows one recall may put into the prompt. */
    internal val maxResults: Int get() = MAX_RECALL_RESULTS

    override val name = "memory_recall"
    override val description = "Search long-term memory by meaning and relation (near notes, and notes linked through other notes), or match a certain word or phrase when the user asks for one (match='words'), or fetch one memory in full by id. Returns top matches with their memory IDs. Use when the user asks about something you may have learned before, or when a truncated preview names an id."

    override fun schema() = JsonObject().apply {
        addProperty("type", "object")
        add("properties", JsonObject().apply {
            add("query", JsonObject().apply {
                addProperty("type", "string")
                addProperty("description", "What to find: a meaning or relation, or the exact word/phrase when match='words'.")
            })
            add("match", JsonObject().apply {
                addProperty("type", "string")
                addProperty("description", "Optional. Set to 'words' when the user asks for a certain word or phrase; returns notes that literally contain it. Leave unset to find by meaning and relation.")
            })
            add("limit", JsonObject().apply {
                addProperty("type", "integer")
                addProperty("description", "Max results. Default 5.")
            })
            // A-79: the full text behind a truncated preview is reachable only
            // if this tool accepts the id it printed. It did not.
            add("id", JsonObject().apply {
                addProperty("type", "string")
                addProperty("description", "A memory id (full, or the unique 8-char id shown in recall results); returns that memory in full instead of searching.")
            })
        })
        // Either query or id is required; enforced in run() with a clear sentence.
        add("required", com.google.gson.JsonArray())
    }

    override suspend fun run(input: JsonObject, ctx: ToolContext): ToolResult {
        val started = System.currentTimeMillis()
        return try {
            recall(input, ctx)
        } catch (e: CancellationException) {
            // A real STOP leaves the coroutine inactive and must propagate.
            // Some database drivers surface a cancelled job as a
            // JobCancellationException while this coroutine is still active;
            // that is a store failure, reported honestly below.
            if (!kotlinx.coroutines.currentCoroutineContext().isActive) throw e
            databaseFailure(e, started)
        } catch (e: Exception) {
            databaseFailure(e, started)
        }
    }

    private fun databaseFailure(e: Throwable, started: Long): ToolResult = ToolResult(
        ok = false,
        output = "",
        error = "memory_recall failed: could not read the memory database " +
            "(${e.javaClass.simpleName}: ${e.message ?: "no message"}). Nothing was recalled.",
        durationMs = System.currentTimeMillis() - started,
    )

    /** The 200-char preview announces itself; the full text is fetched by id. */
    private fun preview(m: KnowledgeEntry): String =
        if (m.content.length > 200) {
            m.content.take(200) +
                "…(memory preview truncated at 200 chars — fetch the full text with " +
                "memory_recall id='${m.id}')"
        } else m.content

    /** Explicit word/phrase request: literal whole-word or phrase matches only. */
    private suspend fun recallLiteral(query: String, limit: Int, t0: Long): ToolResult {
        val hits = db.knowledgeDao().activeAll()
            .filterNot { MemoryCorrections.looksLikeQuestion(it.content) }
            .filter {
                containsLiteralWordOrPhrase(query, it.topic) ||
                    containsLiteralWordOrPhrase(query, it.content)
            }
            .take(limit)
        if (hits.isEmpty()) {
            return ToolResult(
                ok = true,
                output = "No memories matched '$query' by word or phrase.",
                durationMs = System.currentTimeMillis() - t0,
            )
        }
        hits.forEach { db.knowledgeDao().markRecalled(it.id) }
        val out = buildString {
            appendLine("(word/phrase match: notes that literally contain \"$query\")")
            hits.forEach { appendLine("[id=${it.id.take(8)} · word/phrase] ${preview(it)}") }
        }.trimEnd()
        return ToolResult(
            ok = true,
            output = out,
            durationMs = System.currentTimeMillis() - t0,
            citation = Citation("memory", hits.first().id, "memory #${hits.first().id.take(8)}"),
        )
    }

    private suspend fun recall(input: JsonObject, ctx: ToolContext): ToolResult {
        val t0 = System.currentTimeMillis()
        val id = input.get("id")?.takeIf { !it.isJsonNull }?.asString?.trim().orEmpty()
        if (id.isNotEmpty()) {
            // A-79: fetch the exact row a preview named. Finding 13: only an
            // active row may be returned; forgotten and superseded rows stay
            // in the table for audit but are never handed back by recall.
            val dao = db.knowledgeDao()
            var row = dao.getActive(id)
            if (row == null && id.length < 36) {
                // The recall preview prints [id=xxxxxxxx] (first 8 chars).
                // Accept that displayed id when it names exactly one active row.
                val matches = dao.activeRecent(1000).filter {
                    it.id.startsWith(id, ignoreCase = true)
                }
                if (matches.size > 1) {
                    return ToolResult(
                        ok = false, output = "",
                        error = "Memory id '$id' is ambiguous — it matches ${matches.size} active memories. Pass more characters or the full id.",
                        durationMs = System.currentTimeMillis() - t0,
                    )
                }
                if (matches.size == 1) row = matches.single()
            }
            val resolved = row ?: return ToolResult(
                ok = false, output = "",
                error = "No memory with id '$id' is active — it does not exist, or it was forgotten or replaced.",
                durationMs = System.currentTimeMillis() - t0,
            )
            // A stored question is not a fact: older builds wrote pointed
            // questions as "correction" notes ("Where is my kayak stored?.").
            if (MemoryCorrections.looksLikeQuestion(resolved.content)) {
                return ToolResult(
                    ok = false, output = "",
                    error = "Memory id '$id' holds a question, not a stored fact.",
                    durationMs = System.currentTimeMillis() - t0,
                )
            }
            db.knowledgeDao().markRecalled(resolved.id)
            return ToolResult(
                ok = true,
                output = "[id=${resolved.id}] ${resolved.content}",
                durationMs = System.currentTimeMillis() - t0,
                citation = Citation("memory", resolved.id, "memory #${resolved.id.take(8)}"),
            )
        }
        val query = input.get("query")?.takeIf { !it.isJsonNull }?.asString?.trim().orEmpty()
        if (query.isEmpty()) {
            return ToolResult(ok = false, output = "", error = "missing query (or pass id to fetch one memory)", durationMs = System.currentTimeMillis() - t0)
        }
        // #85: `limit` comes from the model and used to be passed straight to
        // the ranker, so limit=100000 asked for the whole memory table. The
        // tool's own ceiling is the cap.
        val limit = recallLimit(input.get("limit")?.takeIf { !it.isJsonNull }?.asInt)
        val match = input.get("match")?.takeIf { !it.isJsonNull }?.asString?.trim()?.lowercase().orEmpty()
        if (match == "words" || match == "word" || match == "phrase") {
            return recallLiteral(query, limit, t0)
        }

        // #14 (code review, 2026-11-20): the raw query used to go straight
        // into a MATCH expression as `"$query*"`. A quote, a colon, a `-`, a
        // stray `*` or a word like OR/NOT/NEAR is FTS4 SYNTAX, so a user
        // asking about C++ or "the "best" way" got a SQLiteException — which
        // the catch below turned into a full-string LIKE, i.e. a silently
        // different (and usually empty) search. [ftsQuery] makes every word a
        // quoted literal, so nothing the user types can be an operator.
        val fts = ftsQuery(query)
        // Candidates are fetched wider than the answer so the ranker, not
        // insertion time, chooses the order. A correction's predecessor and an
        // explicitly forgotten row are already excluded by the ACTIVE queries.
        val strictRaw = if (fts == null) {
            emptyList()
        } else {
            try {
                db.knowledgeDao().searchFtsActive(fts, 50).ifEmpty {
                    db.knowledgeDao().searchLikeActive(query, 50)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                db.knowledgeDao().searchLikeActive(query, 50)
            }
        }
        // A stored question is not an answer. It used to match every word of
        // the question that created it and outrank the real note (score 1.07
        // above the real note's meaning 0.65). Never return one as a memory.
        val strict = strictRaw.filterNot { MemoryCorrections.looksLikeQuestion(it.content) }
        // Fetched at most once, and only when the partial tier's FTS query
        // failed and its candidates have to come from the active store. A
        // correction's predecessor and an explicitly forgotten row are
        // already excluded.
        var active: List<KnowledgeEntry>? = null
        suspend fun activeRows(): List<KnowledgeEntry> {
            active?.let { return it }
            // Finding 13: a database failure is not an empty memory store; let
            // it reach the honest failure handler instead of saying "no match".
            val rows = db.knowledgeDao().activeRecent(500)
                .filterNot { MemoryCorrections.looksLikeQuestion(it.content) }
            active = rows
            return rows
        }

        // A question can share every content word with the sentence that
        // answers it while sharing no complete query set: "who owns the key"
        // and "Alice owns the bag." have no row in common. Only after the
        // strict AND found nothing — and never for a query that spells out a
        // boolean operator — fall back to partial-term candidates. The
        // identifier guard in MemoryLooseMatch keeps "old.keystore" from being
        // answered by a row that names "new.keystore".
        val loose = strict.isEmpty() &&
            !host.vorv.knowledge.MemoryLooseMatch.hasExplicitOperator(query)
        val pool = when {
            strict.isNotEmpty() -> strict
            !loose -> emptyList()
            else -> {
                val orFts = ftsOrQuery(query)
                val partial = if (orFts == null) {
                    emptyList()
                } else {
                    try {
                        db.knowledgeDao().searchFtsActive(orFts, 500)
                    } catch (e: Exception) {
                        // A damaged FTS index still leaves the active rows
                        // readable; the guards below decide what matches.
                        activeRows()
                    }
                }
                runCatching {
                    host.vorv.knowledge.MemoryLooseMatch.candidates(
                        partial.filterNot { MemoryCorrections.looksLikeQuestion(it.content) },
                        query,
                        50,
                    )
                }.getOrDefault(emptyList())
            }
        }
        val ranked = host.vorv.knowledge.MemoryRanker.rank(
            pool,
            query,
            System.currentTimeMillis(),
            limit,
        )
        val results = ranked.map { it.entry }

        // ---- meaning (docs/RULES.md: found by meaning, not only by words) ----
        // The question is compared with the STORED number lists; only the
        // question is sent. No key or no network is not an empty answer: the
        // word matches above are kept and one plain line says why.
        val meaningOn = Attempt.of("reading the meaning setting") { meaningEnabled() } == true
        var meaningHits: List<Pair<KnowledgeEntry, Float>> = emptyList()
        var wordOnlyLine: String? = null
        if (meaningOn) {
            if (meaning == null) {
                wordOnlyLine = WORD_ONLY_NO_KEY
            } else {
                try {
                    meaningHits = meaning.search(query, limit)
                        .filterNot { MemoryCorrections.looksLikeQuestion(it.first.content) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    wordOnlyLine = WORD_ONLY_UNAVAILABLE
                }
            }
        }
        val meaningPrimary = if (meaningOn && wordOnlyLine == null) {
            meaningHits
                .filterNot { MemoryCorrections.looksLikeQuestion(it.first.content) }
                .distinctBy { it.first.id }
                .take(limit)
        } else {
            emptyList()
        }
        val meaningIds = meaningPrimary.mapTo(mutableSetOf()) { it.first.id }
        val wordExtra = results
            .filter { it.id !in meaningIds }
            .take((limit - meaningPrimary.size).coerceAtLeast(0))

        // A multi-hop question has no row that answers it: "where is the key"
        // with "the key is in the bag" and "the bag is in the car" stored.
        // When the question is one of the shapes the walk reads, follow the
        // relations across rows and show the chain that ended the walk.
        //
        // Each hop asks for the active rows that mention the entity it just
        // reached, through the index, instead of handing the walk the newest
        // 500 rows: a premise older than that window would silently vanish
        // from the chain. The query is active-only, so forgetting and
        // supersession apply. The walk parses the question before its first
        // hop, so a question it does not read never reaches the database.
        suspend fun chainRows(entity: String): List<KnowledgeEntry> {
            val match = ftsQuery(entity) ?: return emptyList()
            return db.knowledgeDao().searchFtsActiveAll(match)
                .filterNot { MemoryCorrections.looksLikeQuestion(it.content) }
        }
        val chain = try {
            host.vorv.knowledge.MemoryChainWalk.walk(query) { entity -> chainRows(entity) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The chain is evidence on top of the ranked rows above; a broken
            // index must not fail the whole recall.
            null
        }
        val chainSteps = chain?.steps.orEmpty()
        val emitted = (meaningPrimary.map { it.first.id } + wordExtra.map { it.id }).toMutableSet()
        val chainExtra = chainSteps.filter { it.entry.id !in emitted }.distinctBy { it.entry.id }
        val emittedAll = emitted.toMutableSet().apply { chainExtra.forEach { add(it.entry.id) } }
        val seedEntries = (meaningPrimary.map { it.first } + wordExtra + chainExtra.map { it.entry })
            .distinctBy { it.id }

        // ---- relation (docs/RULES.md: nearness, and through other notes) ----
        // The direct hits above seed the walk. Related rows are shown
        // separately and marked; they are never mixed into direct matches.
        val related = LinkedHashMap<String, Pair<KnowledgeEntry, String>>()
        if (seedEntries.isNotEmpty()) {
            val graphPaths = Attempt.orDefault(
                "walk related memories in the knowledge web",
                emptyList(),
            ) {
                val edges = db.knowledgeGraphDao().recentEdges(1000).map {
                    host.vorv.knowledge.KnowledgeGraph.Edge(
                        it.fromId, it.toId, it.relation, it.weight, ts = it.ts,
                    )
                }
                host.vorv.knowledge.KnowledgeGraph.relationPaths(
                    seeds = seedEntries.map { it.id },
                    edges = edges,
                    maxHops = 2,
                    now = System.currentTimeMillis(),
                )
            }
            for (path in graphPaths) {
                if (related.size >= 5) break
                if (path.nodeId in emittedAll || path.nodeId in related) continue
                val entry = db.knowledgeDao().getActive(path.nodeId) ?: continue
                if (MemoryCorrections.looksLikeQuestion(entry.content)) continue
                val label = if (path.viaIds.isEmpty()) {
                    "related by ${path.relations.joinToString(" → ")} " +
                        String.format(java.util.Locale.US, "%.2f", path.weight)
                } else {
                    "related through ${path.viaIds.joinToString(" → ") { it.take(8) }} " +
                        "(${path.relations.joinToString(" → ")}, " +
                        String.format(java.util.Locale.US, "%.2f", path.weight) + ")"
                }
                related[entry.id] = entry to label
                emittedAll += entry.id
            }
            if (meaningOn && meaning != null) {
                for (seed in seedEntries.take(5)) {
                    if (related.size >= 5) break
                    val near = Attempt.of("find memories near in meaning") { meaning.near(seed, 3) }.orEmpty()
                    for ((entry, closeness) in near) {
                        if (related.size >= 5) break
                        if (entry.id in emittedAll || entry.id in related) continue
                        if (MemoryCorrections.looksLikeQuestion(entry.content)) continue
                        val label = "near in meaning " +
                            String.format(java.util.Locale.US, "%.2f", closeness)
                        related[entry.id] = entry to label
                        emittedAll += entry.id
                    }
                }
            }
        }

        meaningPrimary.forEach { db.knowledgeDao().markRecalled(it.first.id) }
        wordExtra.forEach { db.knowledgeDao().markRecalled(it.id) }
        chainExtra.forEach { db.knowledgeDao().markRecalled(it.entry.id) }
        related.values.forEach { db.knowledgeDao().markRecalled(it.first.id) }

        val scoreById = ranked.associate { it.entry.id to it.score }
        val output = if (
            meaningPrimary.isEmpty() && wordExtra.isEmpty() &&
            chainExtra.isEmpty() && chain?.conclusion == null
        ) {
            buildString {
                append("No memories matched '$query'.")
                wordOnlyLine?.let { append('\n'); append(it) }
            }
        } else {
            buildString {
                if (meaningPrimary.isNotEmpty()) {
                    meaningPrimary.forEach { (m, closeness) ->
                        appendLine(
                            "[id=${m.id.take(8)} · meaning ${String.format(java.util.Locale.US, "%.2f", closeness)}] ${preview(m)}",
                        )
                    }
                    if (wordExtra.isNotEmpty()) {
                        appendLine("(also found by matching words)")
                    }
                }
                if (loose && wordExtra.isNotEmpty()) {
                    appendLine("(partial match: no memory contains every query word)")
                }
                // Memories print as plain sentences, never "topic: content":
                // a topic label ("kayak") must not read as the answer.
                wordExtra.forEach { m ->
                    val score = scoreById[m.id] ?: 0f
                    appendLine(
                        "[id=${m.id.take(8)} · score ${String.format(java.util.Locale.US, "%.2f", score)}] ${preview(m)}",
                    )
                }
                if (chainExtra.isNotEmpty()) {
                    appendLine("Chained evidence for '$query':")
                    chainSteps.forEachIndexed { i, s ->
                        if (s.entry.id in emitted) return@forEachIndexed
                        appendLine(
                            "[id=${s.entry.id.take(8)} · chain ${i + 1}/${chainSteps.size}] ${preview(s.entry)}",
                        )
                    }
                }
                chain?.conclusion?.let { appendLine("Chain conclusion: $it") }
                if (related.isNotEmpty()) {
                    appendLine("Related memories:")
                    related.values.forEach { (m, relation) ->
                        appendLine("[id=${m.id.take(8)} · $relation] ${preview(m)}")
                    }
                }
                wordOnlyLine?.let { appendLine(it) }
            }.trimEnd()
        }
        // Never attach the citation to a stored question: pick the first real
        // memory in the same order the output printed them.
        val cited = meaningPrimary.firstOrNull { !MemoryCorrections.looksLikeQuestion(it.first.content) }?.first
            ?: wordExtra.firstOrNull { !MemoryCorrections.looksLikeQuestion(it.content) }
            ?: chainSteps.firstOrNull { !MemoryCorrections.looksLikeQuestion(it.entry.content) }?.entry
        return ToolResult(
            ok = true,
            output = output,
            durationMs = System.currentTimeMillis() - t0,
            citation = cited?.let { Citation("memory", it.id, "memory #${it.id.take(8)}") },
        )
    }
}
