package host.vorv.appbuild

import host.vorv.data.VorvDatabase
import host.vorv.data.entity.KnowledgeEntry
import host.vorv.data.entity.KnowledgeNodeEntity
import host.vorv.knowledge.KnowledgeGraph
import host.vorv.knowledge.KnowledgeWebMeaning
import host.vorv.knowledge.MeaningRecall
import kotlinx.coroutines.CancellationException
import java.util.UUID

/**
 * Order 11: what one app job taught, kept as a real note in memory and in the
 * knowledge web, and recalled by meaning for later jobs.
 *
 * Grounded in two published designs (sources in WORKLOG.md):
 *  - Reflexion (Shinn et al., NeurIPS 2023): after an attempt, keep a short
 *    verbal post-mortem and put it in front of the next attempt.
 *  - Voyager (Wang et al., 2023): successful work becomes a retrievable
 *    library indexed by description, so later tasks start from what worked.
 *
 * Only measured facts from the job are stored: its plan, the failures the job
 * recorded, the repairs it made and the phone-test result. Nothing is invented
 * and no lesson is written as a success when the job failed.
 */
object JobLessons {

    const val SOURCE = "app-job"

    data class Record(
        val sentence: String,
        val slug: String,
        val planSummary: String,
        val outcome: String,
        val failures: List<String>,
        val repairs: List<String>,
        val tested: String,
    ) {
        /** One plain sentence set the next job can use, built only from this job. */
        fun content(): String = buildString {
            append("App job for \"${sentence.take(160)}\": ")
            if (planSummary.isNotBlank()) append("planned $planSummary. ")
            append("Outcome: $outcome.")
            if (failures.isNotEmpty()) append(" Failures: ${failures.take(4).joinToString("; ")}.")
            if (repairs.isNotEmpty()) append(" Fixed by: ${repairs.take(4).joinToString("; ")}.")
            if (tested.isNotBlank()) append(" Phone test: ${tested.take(160)}.")
        }.take(1200)
    }

    /** Build a record from the saved job state and card. Nothing is invented. */
    fun record(sentence: String, slug: String, state: JobState, card: AppBuildCard): Record {
        val failures = mutableListOf<String>()
        val repairs = mutableListOf<String>()
        for (step in state.steps) {
            if (step.note.contains("repairing")) repairs += "${step.id}: ${step.note}"
            if (step.status == StepStatus.WAITING && step.note.isNotBlank()) failures += "${step.id}: ${step.note}"
        }
        for (line in card.note.split(';')) {
            val t = line.trim()
            if (t.startsWith("model moved to") || t.contains("trying the next model")) failures += t
        }
        val outcome = when {
            card.tested.contains("passed") && !card.tested.contains("failed") -> "passed the phone test"
            card.tested.isNotBlank() -> "built but the phone test failed: ${card.tested.take(120)}"
            card.built.isNotBlank() -> "built, not yet tested"
            else -> "not finished"
        }
        return Record(
            sentence = sentence,
            slug = slug,
            planSummary = card.plan.take(200),
            outcome = outcome,
            failures = failures.map { it.take(220) }.distinct(),
            repairs = repairs.map { it.take(240) }.distinct(),
            tested = card.tested,
        )
    }

    /** The block added to later jobs' prompts. Empty when nothing was recalled. */
    fun promptSection(lessons: List<String>): String = if (lessons.isEmpty()) "" else buildString {
        appendLine("What earlier app jobs taught (real notes saved from past jobs; use them):")
        lessons.forEach { appendLine("- $it") }
    }

    /**
     * Save one job's lesson: a flat memory row (for recall by meaning and by
     * words), a knowledge-web node, and meaning edges when the meaning index
     * is on. A web failure never fails the write.
     */
    suspend fun remember(
        db: VorvDatabase,
        record: Record,
        webMeaning: KnowledgeWebMeaning? = null,
        now: Long = System.currentTimeMillis(),
    ): String {
        val topic = "app-job-" + record.slug.ifBlank { "app" }
        val kd = db.knowledgeDao()
        val previous = kd.activeRecent(500)
            .filter { it.source == SOURCE && it.topic == topic }
            .maxByOrNull { it.ts }
        val id = UUID.randomUUID().toString()
        val content = record.content()
        kd.upsert(
            KnowledgeEntry(
                id = id,
                ts = now,
                topic = topic,
                content = content,
                source = SOURCE,
                citationType = "memory",
                citationRef = id,
                confidence = 0.85f,
                supersedesId = previous?.id,
            ),
        )
        try {
            val node = KnowledgeNodeEntity(
                id = id,
                kind = "lesson",
                topic = topic,
                content = content,
                source = SOURCE,
                citationType = "memory",
                citationRef = id,
                salience = 0.8f,
                accessCount = 0,
                lastAccessedAt = now,
            )
            db.knowledgeGraphDao().upsertNode(node)
            webMeaning?.linkNode(node)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The flat row above is already saved; the web catches up later.
        }
        return id
    }

    /**
     * Recall real lessons for a new sentence: meaning first (when enabled and
     * a key is present), then word matches, then the newest lessons. No made-up
     * text is ever returned.
     */
    suspend fun recall(
        db: VorvDatabase,
        meaning: MeaningRecall?,
        meaningEnabled: Boolean,
        sentence: String,
        limit: Int = 4,
    ): List<String> {
        val rows = db.knowledgeDao().activeRecent(500).filter { it.source == SOURCE }
        if (rows.isEmpty()) return emptyList()
        val out = LinkedHashMap<String, String>()
        if (meaning != null && meaningEnabled) {
            val hits = try {
                meaning.search("app job: $sentence", limit * 2)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
            for ((entry, _) in hits) {
                if (entry.source == SOURCE && out.size < limit) out[entry.id] = entry.content
            }
        }
        if (out.size < limit) {
            val tokens = KnowledgeGraph.tokenize(sentence).toSet()
            rows.map { e -> e to KnowledgeGraph.tokenize("${e.topic} ${e.content}").count { it in tokens } }
                .filter { it.second > 0 }
                .sortedByDescending { it.second }
                .forEach { (e, _) -> if (out.size < limit) out[e.id] = e.content }
        }
        if (out.size < limit) {
            rows.sortedByDescending { it.ts }.forEach { e -> if (out.size < limit) out[e.id] = e.content }
        }
        return out.values.take(limit).toList()
    }
}
