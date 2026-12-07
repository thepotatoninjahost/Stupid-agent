package host.vorv.learn

import java.security.MessageDigest

/**
 * The learning ledger, as rules rather than as storage.
 *
 * Every interaction becomes one row; a row is either training material or
 * evidence. The rules here are pure so they can be tested without Android:
 * when a turn is a correction, how a repeat strengthens a fact, which rows may
 * ever be a training target, and which slice is validation.
 *
 * Storage (Room) and the caller (AgentViewModel, CognitiveKernel) are thin and
 * sit on top of [ingest] and [dataset].
 */
object LearningLedger {

    const val MAX_ROWS = 200_000
    const val MAX_WEIGHT = 3.0
    const val VAL_FRACTION = 0.10

    /** Below this many answerable rows, holding out a slice would hold out all of it. */
    const val MIN_FOR_VAL = 10

    const val CORRECTION_WEIGHT = 2.0
    const val RECOVERY_WEIGHT = 1.5
    const val DISTIL_WEIGHT = 1.0
    const val CHAT_WEIGHT = 0.6
    const val RESEARCH_WEIGHT = 0.5

    enum class Kind {
        CHAT_USER, CHAT_ASSISTANT, TASK, TOOL_CALL, OUTCOME,
        CORRECTION, RESEARCH_NOTE, TEACHER_DISTIL, PLAN, PATCH, BUILD_RESULT,
        ;

        /** Only these may appear as an answer the model is trained to produce. */
        val isTrainingTarget: Boolean
            get() = this == CHAT_ASSISTANT || this == CORRECTION ||
                this == TEACHER_DISTIL || this == PLAN || this == PATCH
    }

    enum class Split { TRAIN, VAL }

    data class Row(
        val id: Long = 0,
        val ts: Long,
        val kind: Kind,
        val sessionId: String = "",
        val inputText: String = "",
        val outputText: String = "",
        val toolCsv: String = "",
        val ok: Boolean? = null,
        val errorClass: String? = null,
        val engineLabel: String = "",
        val sourceUrl: String? = null,
        val quote: String? = null,
        val weight: Double = 1.0,
        val dedupeKey: String = "",
        val split: Split = Split.TRAIN,
        val tokenCount: Int = 0,
    )

    data class Example(val kind: Kind, val input: String, val output: String, val weight: Double)

    data class DatasetStats(
        val rows: Int,
        val examples: Int,
        val trainRows: Int,
        val valRows: Int,
        val dedupeRatio: Double,
    )

    private val negativeOpeners = listOf(
        "no", "nope", "wrong", "that's wrong", "thats wrong", "incorrect",
        "not right", "instead", "use ", "don't", "do not", "stop",
    )

    /**
     * A correction is a user turn straight after an assistant turn that either
     * starts with a negation or repeats the same work with different wording.
     * Deterministic on purpose: a guess here becomes a wrong weight forever.
     */
    fun isCorrection(
        userText: String,
        previousAssistant: String?,
        previousUser: String? = null,
    ): Boolean {
        if (previousAssistant.isNullOrBlank()) return false
        val t = userText.trim().lowercase()
        if (t.isEmpty()) return false
        if (negativeOpeners.any { opener ->
                val o = opener.trim()
                t == o || t.startsWith("$o,") || t.startsWith("$o ")
            }
        ) return true
        // A-22: same intent means the same request in new words. Comparing
        // with the ASSISTANT text counted a user turn that echoed the answer
        // as a correction (the strongest signal) while a real re-ask scored
        // low. Compare with the previous USER turn; fall back to the old
        // behaviour only when the caller has no previous user text.
        val a = words(t)
        val b = words((previousUser ?: previousAssistant).lowercase())
        if (a.isEmpty() || b.isEmpty()) return false
        return a.intersect(b).size.toDouble() / a.size >= 0.6
    }

    /** A-268 — what one chat message contributes to the pairing state. */
    data class TurnPair(val kind: Kind, val input: String, val output: String)

    /**
     * A-268 — the pairing rule for one persisted message, or null when the
     * message is a transcript entry rather than a turn.
     *
     * The ViewModel calls this for every message it persists. A busy echo, a
     * canned hint or a boot kick-off note must never overwrite the pairing
     * state: before this rule, typing "stop" while a task ran made "stop" the
     * prompt of the running task's answer.
     *
     * #176 — [promptText] is the prompt the assistant turn itself answered,
     * carried on the message; it is not "the last user text seen". The caller
     * also passes the assistant turn that preceded a user message, so a
     * correction no longer waits for an earlier write coroutine to publish it.
     */
    fun pairFor(
        role: String,
        content: String,
        learnable: Boolean,
        promptText: String?,
        lastAssistantText: String?,
        lastUserText: String? = null,
    ): TurnPair? {
        if (!learnable) return null
        return if (role == "user") {
            if (isCorrection(content, lastAssistantText, lastUserText)) {
                TurnPair(Kind.CORRECTION, lastAssistantText.orEmpty(), content)
            } else {
                TurnPair(Kind.CHAT_USER, content, "")
            }
        } else {
            TurnPair(Kind.CHAT_ASSISTANT, promptText.orEmpty(), content)
        }
    }

    fun weightFor(kind: Kind, dedupeRepeats: Int = 0): Double {
        val base = when (kind) {
            Kind.CORRECTION -> CORRECTION_WEIGHT
            Kind.OUTCOME -> RECOVERY_WEIGHT
            Kind.TEACHER_DISTIL, Kind.TASK -> DISTIL_WEIGHT
            Kind.RESEARCH_NOTE -> RESEARCH_WEIGHT
            else -> CHAT_WEIGHT
        }
        return (base + 0.1 * dedupeRepeats).coerceAtMost(MAX_WEIGHT)
    }

    fun dedupeKey(kind: Kind, input: String, output: String): String =
        sha256("$kind|${normalise(input)}|${normalise(output)}")

    /** A tool log can be megabytes; a ledger row is evidence, not a dump. */
    const val MAX_TEXT = 4_000

    /** Appends only the characters that still fit, never materialising the rest. */
    private fun StringBuilder.appendBounded(text: String) {
        val room = MAX_TEXT - length
        if (room <= 0) return
        append(text, 0, minOf(text.length, room))
    }

    /**
     * One tool call, as a ledger row.
     *
     * The two tools that build and install an APK land as [Kind.BUILD_RESULT]
     * so a failed build can be weighed differently from a chat turn; every
     * other tool is [Kind.TOOL_CALL]. Neither is a training *target* — they are
     * the context that says what actually happened, which is the half the
     * trainer has never had.
     */
    fun toolRow(
        ts: Long,
        tool: String,
        ok: Boolean,
        output: String,
        stderr: String,
        error: String? = null,
    ): Row = Row(
        ts = ts,
        kind = if (tool == "build_app" || tool == "native_test") Kind.BUILD_RESULT else Kind.TOOL_CALL,
        sessionId = "tool",
        inputText = tool.take(MAX_TEXT),
        // A-141: cap every append. Building the whole log first and taking
        // 4,000 characters at the end still allocated the whole log — a 200 MB
        // build output became 200 MB of transient strings.
        outputText = buildString {
            appendBounded(output)
            if (!error.isNullOrBlank()) {
                appendBounded("\n--- error ---\n")
                appendBounded(error)
            }
            if (stderr.isNotBlank()) {
                appendBounded("\n--- stderr ---\n")
                appendBounded(stderr)
            }
        },
        toolCsv = tool,
        ok = ok,
        errorClass = if (ok) null else "tool:$tool",
    )

    /**
     * Adds the row to [existing], or strengthens the row it duplicates.
     * Returns the ledger that should be stored.
     */
    fun ingest(existing: List<Row>, row: Row): List<Row> {
        val key = row.dedupeKey.ifBlank { dedupeKey(row.kind, row.inputText, row.outputText) }
        val keyed = existing.map {
            if (it.dedupeKey.isBlank()) it.copy(dedupeKey = dedupeKey(it.kind, it.inputText, it.outputText)) else it
        }
        val match = keyed.indexOfFirst { it.dedupeKey == key }
        val updated = when {
            match >= 0 -> keyed.toMutableList().also { list ->
                val prev = list[match]
                list[match] = prev.copy(
                    weight = (prev.weight + 0.1).coerceAtMost(MAX_WEIGHT),
                    ts = maxOf(prev.ts, row.ts),
                )
            }
            keyed.size >= MAX_ROWS -> prune(
                keyed + row.copy(
                    dedupeKey = key,
                    weight = weightFor(row.kind),
                )
            )
            else -> keyed + row.copy(
                dedupeKey = key,
                weight = weightFor(row.kind),
            )
        }
        return updated
    }

    /**
     * Oldest, lowest-weight rows go first; corrections are the last to be
     * dropped.
     *
     * A-21: the old version counted corrections in `dropCount` but excluded
     * them from the candidates, so it returned more than [keep] rows whenever
     * corrections outnumbered the allowed drops. The cap is a cap: when there
     * is nothing else left to drop, the oldest, lowest-weight corrections go
     * too — last, not never.
     */
    fun prune(rows: List<Row>, keep: Int = MAX_ROWS): List<Row> {
        val limit = keep.coerceAtLeast(0)
        if (rows.size <= limit) return rows
        val dropCount = rows.size - limit
        val dropIndexes = rows.indices
            .sortedWith(
                compareBy(
                    { rows[it].kind == Kind.CORRECTION },
                    { rows[it].weight },
                    { rows[it].ts },
                ),
            )
            .take(dropCount)
            .toSet()
        return rows.filterIndexed { index, _ -> index !in dropIndexes }
    }

    /**
     * Validation is the newest tenth of the answerable rows, so a validation
     * score always tests the future. The boundary is recomputed when the corpus
     * is built (never per insert) so the instrument stays stable while rows
     * arrive.
     *
     * C-3 (code review, 2026-11-20): the hold-out set only ever GROWS. Rows
     * already marked [Split.VAL] stay validation for good — the old code
     * recomputed the newest tenth by position and relabelled last
     * generation's validation rows TRAIN as soon as newer rows arrived, so
     * every later validation loss was partly measured on data the model had
     * fitted. A row that was used for validation is never also trained on.
     */
    fun assignSplits(rows: List<Row>): List<Row> {
        // #59: mark by POSITION, not dedupeKey. A row constructed without a
        // key has "", and the old key-set then made every blank-key row VAL
        // as soon as one of them was in the newest slice.
        val answerable = rows.withIndex()
            .filter { it.value.kind.isTrainingTarget }
            .sortedWith(compareBy({ it.value.ts }, { it.value.dedupeKey }, { it.index }))
        if (answerable.isEmpty()) return rows.map { if (it.split == Split.VAL) it else it.copy(split = Split.TRAIN) }
        // Fewer than ten answerable rows means there is no "newest tenth" worth
        // holding out: everything trains, so the first generation can exist.
        val newestCount = if (answerable.size < MIN_FOR_VAL) 0 else
            kotlin.math.max(1, kotlin.math.round(answerable.size * VAL_FRACTION).toInt())
        // Sticky: what was already held out plus the current newest slice.
        val valIndices = rows.indices.filter { rows[it].split == Split.VAL }.toMutableSet()
        valIndices += answerable.takeLast(newestCount).map { it.index }
        return rows.mapIndexed { i, row ->
            if (i in valIndices) row.copy(split = Split.VAL) else row.copy(split = Split.TRAIN)
        }
    }

    /**
     * Training material: only answerable rows with an output, never a tool
     * result or web HTML as the target.
     */
    fun dataset(rows: List<Row>, includeVal: Boolean = false): List<Example> = assignSplits(rows)
        .asSequence()
        .filter { it.kind.isTrainingTarget && it.outputText.isNotBlank() && it.inputText.isNotBlank() }
        .filter { includeVal || it.split == Split.TRAIN }
        .map { Example(it.kind, it.inputText, it.outputText, it.weight) }
        .toList()

    fun stats(rows: List<Row>): DatasetStats {
        val split = assignSplits(rows)
        val examples = dataset(split, includeVal = false)
        val answerable = rows.count { it.kind.isTrainingTarget }
        val distinct = rows.map { it.dedupeKey }.distinct().size
        return DatasetStats(
            rows = rows.size,
            examples = examples.size,
            trainRows = split.count { it.kind.isTrainingTarget && it.split == Split.TRAIN },
            valRows = split.count { it.kind.isTrainingTarget && it.split == Split.VAL },
            dedupeRatio = if (rows.isEmpty()) 0.0 else 1.0 - distinct.toDouble() / rows.size,
        )
    }

    /**
     * The export the GPU pipeline reads; one line per example, no credentials.
     *
     * Every answerable row goes in, including the phone's validation tenth,
     * because the split is made once, by tools/train/prepare_corpus.py, with
     * the same rule. Exporting only the training side here would leave the
     * trainer's manifest and the phone's numbers disagreeing about how much
     * data exists.
     */
    fun exportJsonl(rows: List<Row>): String = dataset(rows, includeVal = true).joinToString("\n") { e ->
        """{"kind":"${e.kind}","input":${json(e.input)},"output":${json(e.output)},"weight":${e.weight}}"""
    }

    /**
     * A-272 — how many lines [exportJsonl] writes: one per answerable
     * example. A ledger also holds tool calls, blank turns and one-sided
     * pairs that never enter the file, so `rows.size` is not that number and
     * must not be the one spoken to the owner.
     */
    fun exportCount(rows: List<Row>): Int = dataset(rows, includeVal = true).size

    fun forget(rows: List<Row>, topic: String): List<Row> {
        // #58: a plain substring match deleted "start", "party" and "article"
        // when the owner asked to forget "art". A topic matches only as whole
        // words, and every word of a multi-word topic must be present.
        val needles = topic.trim().lowercase().split(Regex("[^a-z0-9]+"))
            .filter { it.isNotEmpty() }
        if (needles.isEmpty()) return rows
        fun matches(text: String?): Boolean {
            if (text.isNullOrBlank()) return false
            val lower = text.lowercase()
            return needles.all { n ->
                Regex("(?<![a-z0-9])" + Regex.escape(n) + "(?![a-z0-9])").containsMatchIn(lower)
            }
        }
        return rows.filterNot {
            matches(it.inputText) || matches(it.outputText) || matches(it.quote)
        }
    }

    private fun words(s: String): Set<String> = s
        .split(Regex("[^a-z0-9]+"))
        .filter { it.length >= 3 && it !in stopWords }
        .toSet()

    private val stopWords = setOf("the", "and", "for", "that", "this", "with", "you", "your", "not", "please")

    private fun normalise(s: String): String = s.trim().lowercase().replace(Regex("\\s+"), " ")

    private fun json(s: String): String = buildString {
        append('"')
        for (c in s) when (c) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
        }
        append('"')
    }

    private fun sha256(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
}
