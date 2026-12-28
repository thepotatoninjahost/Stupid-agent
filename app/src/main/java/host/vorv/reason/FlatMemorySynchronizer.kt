package host.vorv.reason

/**
 * Flat memory -> symbolic beliefs (docs/PLAN-REASONING-CORE.md §7).
 *
 * The associative `knowledge` table is the associative layer; the belief store
 * is the truth layer. This is the one honest bridge between them:
 *
 * - only ACTIVE flat rows are imported, so a retired fact never re-enters the
 *   truth layer;
 * - every imported evidence row cites the flat row's own id, so an answer can
 *   be traced back to the row it came from;
 * - evidence ids are deterministic, so refreshing twice imports nothing twice
 *   and never inflates a confidence;
 * - a row that becomes inactive (forgotten or superseded) has its imported
 *   evidence retracted, so answers derived from it stop being provable;
 * - a statement that already entered the belief store from the user's own
 *   message (or a correction), or that the same flat row already
 *   contributed, is NOT counted a second time: it is one piece of evidence,
 *   not two.
 *
 * It imports only short, fact-like sentences from known fact-writing sources.
 * Lesson prose ("App job for ...") is prose, not a relation, and is left alone.
 *
 * Coverage is the queue's job, not a read window's. The bridge used to read
 * the newest N active rows and call that the flat memory; a row older than N
 * was unreachable from the truth layer, for good. Now the reader offers the
 * rows whose import is still owed — the fresh ones first, the backlog from
 * the oldest end — so every stored row reaches the truth layer, in bounded
 * batches, over as many turns as the backlog needs, and across restarts.
 */
class FlatMemorySynchronizer(
    private val reader: FlatMemoryReader,
    private val store: BeliefStore,
    private val maintenance: TruthMaintenance,
    private val workingMemory: WorkingMemory,
    private val now: () -> Long = System::currentTimeMillis,
) {

    data class Report(
        val scanned: Int = 0,
        val imported: Int = 0,
        val skipped: Int = 0,
        val retracted: Int = 0,
    )

    suspend fun sync(): Report {
        reader.prepareImportQueue()

        var imported = 0
        var skipped = 0
        var retracted = 0
        var scanned = 0

        // 1. Retire: an imported row that is no longer active loses its
        //    evidence. The queue knows which rows were imported, so this is
        //    one indexed read plus one lookup per retired row — not a walk
        //    over every piece of evidence the bridge ever wrote.
        for (rowId in reader.retiredRowIds(RETIRE_BUDGET)) {
            retracted += retractRow(rowId)
            reader.markHandled(rowId)
        }

        // 2. Import what is owed: the fresh rows first, then the oldest
        //    pending rows. Both batches are bounded, so a turn never pays for
        //    the whole table.
        val fresh = reader.pendingFacts(FRESH_BUDGET, reader.newestImportedTs())
        val backlog = reader.backlogFacts(BACKLOG_BUDGET)
        val seen = HashSet<String>()
        for (row in fresh + backlog) {
            if (!seen.add(row.id)) continue
            scanned += 1
            if (!reader.isActive(row.id)) {
                // The row was retired before the bridge got to it. Anything it
                // contributed still has to go.
                retracted += retractRow(row.id)
                reader.markHandled(row.id)
                skipped += 1
                continue
            }
            val outcome = importRow(row)
            imported += outcome.imported
            skipped += outcome.skipped
            retracted += outcome.retracted
            reader.markImported(row.id)
        }

        return Report(scanned = scanned, imported = imported, skipped = skipped, retracted = retracted)
    }

    private data class Outcome(val imported: Int = 0, val skipped: Int = 0, val retracted: Int = 0)

    /**
     * Import one flat row's statements.
     *
     * A row whose CONTENT changed in place keeps its id, so it stays "active"
     * and the statement the row no longer makes must lose its evidence. The
     * bridge's own evidence for that row is found by its id prefix and the
     * row it cites, so no other evidence is touched.
     */
    private suspend fun importRow(row: FlatFact): Outcome {
        if (row.source !in IMPORTABLE_SOURCES) {
            // Not a fact the user asked to remember. It is marked done, so
            // the queue does not keep offering it.
            return Outcome(skipped = 1)
        }
        val statements = statementsOf(row)
        val expectedIds = statements.map { evidenceIdOf(row.id, it.term.key) }.toSet()

        var retracted = 0
        for (evidence in bridgeEvidence(row.id)) {
            if (evidence.retractedAt != null) continue
            if (evidence.id in expectedIds) continue
            maintenance.retract(evidence.beliefKey, evidence.id, now())
            retracted += 1
        }

        var imported = 0
        var skipped = 0
        for (statement in statements) {
            val term = statement.term
            val evidenceId = evidenceIdOf(row.id, term.key)
            val belief = store.get(term.key)
            // Belt and braces with the row-id check below: the evidence id
            // is deterministic, so the same row and term always map to it.
            // Only ACTIVE evidence counts: a row that was edited and later
            // edited back must become provable again, and its retracted
            // evidence row still carries the same id.
            if (belief != null && belief.activeEvidence().any { it.id == evidenceId }) {
                skipped += 1
                continue
            }
            if (isEcho(belief, statement, row)) {
                skipped += 1
                continue
            }
            val source = sourceFor(row)
            val updated = maintenance.append(
                term = term,
                source = source,
                negated = statement.negated,
                weight = weightFor(row, source),
                taskId = null,
                citationType = row.citationType.ifBlank { "memory" },
                citationRef = row.id,
                at = row.ts,
                id = evidenceId,
            )
            workingMemory.remember(term, salience = updated.salience, at = row.ts)
            imported += 1
        }
        return Outcome(imported = imported, skipped = skipped, retracted = retracted)
    }

    /** Retract every piece of evidence this bridge took from one flat row. */
    private suspend fun retractRow(rowId: String): Int {
        var retracted = 0
        for (evidence in bridgeEvidence(rowId)) {
            if (evidence.retractedAt != null) continue
            maintenance.retract(evidence.beliefKey, evidence.id, now())
            retracted += 1
        }
        return retracted
    }

    /** The bridge's own evidence for one flat row, and nothing else. */
    private suspend fun bridgeEvidence(rowId: String): List<Evidence> =
        store.evidenceWithPrefixAndCitation(EVIDENCE_PREFIX, rowId)

    /**
     * The same statement already entered the belief store another way: from the
     * user's own message, from a correction, or from this same flat row. That
     * is one piece of evidence, not two.
     */
    private fun isEcho(belief: Belief?, statement: ExtractedStatement, row: FlatFact): Boolean {
        if (belief == null) return false
        val active = belief.activeEvidence()
        if (active.any { it.source in ECHO_SOURCES && it.negated == statement.negated }) return true
        if (active.any { it.citationRef == row.id && it.negated == statement.negated }) return true
        return false
    }

    /** Only short, fact-like sentences become relations. */
    private fun statementsOf(row: FlatFact): List<ExtractedStatement> {
        val content = row.content.trim()
        if (content.isEmpty() || content.length > MAX_CONTENT_CHARS) return emptyList()
        if (content.endsWith("?")) return emptyList()
        val extraction = Extract.userMessage(content)
        return extraction.statements.filter { statement ->
            val term = statement.term
            term.relation in SUPPORTED_RELATIONS &&
                term.subject.isNotEmpty() &&
                term.objectValue.isNotEmpty() &&
                term.subject.length <= MAX_PART_CHARS &&
                term.objectValue.length <= MAX_PART_CHARS &&
                !looksLikeClause(term.objectValue)
        }
    }

    /**
     * A value with a clause inside it ("succeeded and everything works") is a
     * sentence the model wrote, not a value. Importing it would make a belief
     * nobody can read or refute.
     */
    private fun looksLikeClause(value: String): Boolean =
        CLAUSE_MARKERS.any { value.contains(it) }

    private fun sourceFor(row: FlatFact): EvidenceSource = when (row.source) {
        "user-correction" -> EvidenceSource.CORRECTION
        else -> EvidenceSource.TOOL
    }

    /**
     * The flat row's own confidence, never above the weight its source is
     * allowed to carry in the truth layer (docs/PLAN-REASONING-CORE.md §4.2).
     */
    private fun weightFor(row: FlatFact, source: EvidenceSource): Double =
        row.confidence.toDouble().coerceAtMost(source.weight).coerceAtLeast(0.05)

    companion object {
        const val EVIDENCE_PREFIX = "flat-memory:"

        /** Only these sources write facts a user asked to remember. */
        val IMPORTABLE_SOURCES = setOf("memory_write", "user-correction")

        /** Relations the extractor produces and the rules understand. */
        val SUPPORTED_RELATIONS = setOf(
            "located-in", "owns", "contains", "needs", "links-to", "part-of", "is-a", "is",
        )

        /** A statement that already came from the user is an echo, not support. */
        private val ECHO_SOURCES = setOf(EvidenceSource.USER, EvidenceSource.CORRECTION)

        /** Words that turn a value into a clause. */
        private val CLAUSE_MARKERS = listOf(
            " and ", " but ", " because ", " so that ", " which ", " while ", " then ",
        )

        private const val MAX_CONTENT_CHARS = 240
        private const val MAX_PART_CHARS = 40

        /**
         * Upper bound on the rows one refresh may look at.
         *
         * The bridge runs on the turn path, so the work per turn is bounded.
         * The bound is on work, not on coverage: what is left over stays in
         * the queue and is picked up by the next refresh.
         */
        const val MAX_ROWS = 2000

        /** Fresh rows first: a fact stored just now is not made to wait. */
        const val FRESH_BUDGET = 500

        /** The backlog, oldest first: an old fact is never starved. */
        const val BACKLOG_BUDGET = MAX_ROWS - FRESH_BUDGET

        /** Rows whose evidence has to be retracted in this refresh. */
        const val RETIRE_BUDGET = 500

        /** Deterministic evidence id: the same row and term always map to it. */
        fun evidenceIdOf(rowId: String, termKey: String): String =
            EVIDENCE_PREFIX + hex(rowId) + ":" + hex(termKey)

        /** The flat row an imported evidence row came from, if any. */
        fun rowIdOf(evidenceId: String): String? {
            if (!evidenceId.startsWith(EVIDENCE_PREFIX)) return null
            val parts = evidenceId.removePrefix(EVIDENCE_PREFIX).split(":")
            if (parts.size != 2) return null
            return unhex(parts[0])
        }

        private fun hex(text: String): String {
            val sb = StringBuilder()
            for (byte in text.toByteArray(Charsets.UTF_8)) {
                sb.append("%02x".format(byte.toInt() and 0xff))
            }
            return sb.toString()
        }

        private fun unhex(text: String): String? = try {
            if (text.isEmpty() || text.length % 2 != 0) return null
            val bytes = ByteArray(text.length / 2) { index ->
                text.substring(index * 2, index * 2 + 2).toInt(16).toByte()
            }
            String(bytes, Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }
}
