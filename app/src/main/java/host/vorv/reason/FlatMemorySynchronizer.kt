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

    /** Rows already imported in this process, with the ts they had then. */
    private val importedRows = HashMap<String, Long>()

    suspend fun sync(): Report {
        val rows = reader.activeFacts(MAX_ROWS)
        var imported = 0
        var skipped = 0
        var retracted = 0

        // Every evidence row this bridge owns, grouped by the flat row it
        // came from. The bridge owns its rows by a deterministic id prefix,
        // so this is a range read on the evidence ids, not a walk over every
        // belief in the store.
        val owned = LinkedHashMap<String, MutableList<Pair<String, Evidence>>>()
        for (evidence in store.evidenceWithPrefix(EVIDENCE_PREFIX)) {
            if (evidence.retractedAt != null) continue
            val rowId = rowIdOf(evidence.id) ?: continue
            owned.getOrPut(rowId) { mutableListOf() } += evidence.beliefKey to evidence
        }

        // 1. Reconcile: an imported row that is no longer active loses its
        //    evidence. The row stays in the store as history. Each imported
        //    row is asked about itself, so a row that fell outside the read
        //    window is still retired when it is forgotten or superseded.
        for ((rowId, entries) in owned) {
            if (reader.isActive(rowId)) continue
            for ((beliefKey, evidence) in entries) {
                maintenance.retract(beliefKey, evidence.id, now())
                retracted += 1
            }
            importedRows.remove(rowId)
        }

        // 2. Import active rows, newest first.
        for (row in rows.sortedByDescending { it.ts }) {
            if (row.source !in IMPORTABLE_SOURCES) {
                skipped += 1
                continue
            }
            if (importedRows[row.id] == row.ts) {
                // Already imported in this process and unchanged: nothing to do.
                skipped += 1
                continue
            }
            val statements = statementsOf(row)
            // A row whose CONTENT changed in place keeps its id, so it stays
            // "active" and the reconcile step above keeps its old evidence.
            // The statement the row no longer makes must lose its evidence.
            val expectedIds = statements.map { evidenceIdOf(row.id, it.term.key) }.toSet()
            for ((beliefKey, evidence) in owned[row.id].orEmpty()) {
                if (evidence.id in expectedIds) continue
                maintenance.retract(beliefKey, evidence.id, now())
                retracted += 1
            }
            if (statements.isEmpty()) {
                skipped += 1
                continue
            }
            var importedThisRow = 0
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
                importedThisRow += 1
            }
            if (importedThisRow > 0) importedRows[row.id] = row.ts
        }

        return Report(scanned = rows.size, imported = imported, skipped = skipped, retracted = retracted)
    }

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

        /** Upper bound on the rows one refresh imports, newest first. */
        const val MAX_ROWS = 2000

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
