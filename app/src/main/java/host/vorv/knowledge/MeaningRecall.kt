package host.vorv.knowledge

import host.vorv.data.entity.KnowledgeEntry

/**
 * Finding a note by what it MEANS, not by the words it shares with the
 * question.
 *
 * The owner's rule (docs/RULES.md): "Keyword matching is how things are lost or
 * over looked... unless you know exactly what you are looking for, and if you
 * know exactly what you are looking for then you don't really need to look for
 * it." A note about "the car" must answer "my vehicle".
 *
 * This is the seam the recall tool depends on. [MemoryMeaningIndex] is the
 * production implementation: notes and questions become number lists through
 * the owner's existing cloud key, and the lists are compared by closeness.
 */
interface MeaningRecall {
    /**
     * The active notes closest in MEANING to [query], best first, each with a
     * 0..1 closeness. An empty list is a real answer (nothing is close).
     */
    suspend fun search(query: String, limit: Int): List<Pair<KnowledgeEntry, Float>>

    /**
     * Active notes near [entry] in meaning, best first, excluding [entry]
     * itself. The default is empty so older lookup-only implementations keep
     * working; [MemoryMeaningIndex] computes it from stored vectors.
     */
    suspend fun near(entry: KnowledgeEntry, limit: Int): List<Pair<KnowledgeEntry, Float>> = emptyList()

    /**
     * Embed notes that are new or changed. Called right after a note is
     * written, so a lookup does not re-send the whole memory.
     */
    suspend fun index(entries: List<KnowledgeEntry>)
}

/**
 * The meaning search could not run: no key, no network, the provider refused,
 * or it answered something unusable. [reason] is a short sentence for the log,
 * never shown raw to the owner.
 */
class MeaningUnavailable(val reason: String) : Exception(reason)
