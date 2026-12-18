package host.vorv.reason

import java.util.UUID

/** Weighted evidence sources from docs/PLAN-REASONING-CORE.md §4.2. */
enum class EvidenceSource(val weight: Double, val id: String) {
    USER(0.6, "user"),
    CORRECTION(0.6, "correction"),
    TOOL(0.9, "tool"),
    WEB(0.7, "web"),
    INFERENCE(0.9, "inference"),
    MODEL(0.2, "model");

    companion object {
        fun parse(raw: String?): EvidenceSource {
            val key = raw?.trim()?.lowercase().orEmpty()
            return entries.firstOrNull { it.name.equals(key, ignoreCase = true) || it.id == key } ?: USER
        }
    }
}

/**
 * One append-only piece of evidence. A correction writes a negative row on the
 * old belief and a positive row on the new one; retraction stamps the row and
 * leaves it in place so history stays visible.
 */
data class Evidence(
    val id: String = UUID.randomUUID().toString(),
    val beliefKey: String,
    val source: EvidenceSource,
    val weight: Double = source.weight,
    val negated: Boolean = false,
    val taskId: String? = null,
    val citationType: String = "memory",
    val citationRef: String? = null,
    val at: Long = System.currentTimeMillis(),
    val retractedAt: Long? = null,
)
