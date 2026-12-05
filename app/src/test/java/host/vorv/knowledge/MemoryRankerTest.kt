package host.vorv.knowledge

import host.vorv.data.entity.KnowledgeEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The ranker is pure, so these tests pin the ordering rules without a device:
 * confidence, source weight and recency decide the order, not insertion time.
 */
class MemoryRankerTest {

    private val now = 1_800_000_000_000L
    private val day = 86_400_000L

    private fun entry(
        id: String,
        content: String = "The porch light timer is set by the front door.",
        topic: String = "porch-light-timer",
        confidence: Float = 0.9f,
        source: String = "user-taught",
        ts: Long = now,
    ) = KnowledgeEntry(
        id = id,
        ts = ts,
        topic = topic,
        content = content,
        source = source,
        citationType = "memory",
        confidence = confidence,
    )

    @Test
    fun `confidence breaks a tie at equal recency and source`() {
        val low = entry("low", confidence = 0.3f)
        val high = entry("high", confidence = 0.95f)
        val ranked = MemoryRanker.rank(listOf(low, high), "porch light timer", now, 5)
        assertEquals(listOf("high", "low"), ranked.map { it.entry.id })
    }

    @Test
    fun `a trusted source outranks a self-reflection`() {
        val note = entry("note", source = "reflection")
        val taught = entry("taught", source = "user-taught")
        val ranked = MemoryRanker.rank(listOf(note, taught), "porch light timer", now, 5)
        assertEquals(listOf("taught", "note"), ranked.map { it.entry.id })
    }

    @Test
    fun `recency breaks a tie at equal confidence and source`() {
        val old = entry("old", ts = now - 180 * day)
        val recent = entry("recent", ts = now - day)
        val ranked = MemoryRanker.rank(listOf(old, recent), "porch light timer", now, 5)
        assertEquals(listOf("recent", "old"), ranked.map { it.entry.id })
    }

    @Test
    fun `more query overlap scores higher`() {
        val query = "deployment key rotation"
        val tokens = KnowledgeGraph.tokenize(query).toSet()
        val full = entry("full", content = "The deployment key rotation is monthly.")
        val partial = entry("partial", content = "The deployment happens on Fridays.")
        assertTrue(
            MemoryRanker.score(full, tokens, now) > MemoryRanker.score(partial, tokens, now),
        )
    }

    @Test
    fun `limit is honoured and empty input is safe`() {
        val entries = (1..5).map { entry("e$it") }
        assertEquals(2, MemoryRanker.rank(entries, "porch", now, 2).size)
        assertTrue(MemoryRanker.rank(emptyList(), "porch", now, 5).isEmpty())
        assertTrue(MemoryRanker.rank(entries, "porch", now, 0).isEmpty())
    }

    @Test
    fun `an empty query still ranks by evidence rather than crashing`() {
        val low = entry("low", confidence = 0.2f, source = "reflection")
        val high = entry("high", confidence = 1.0f, source = "user-taught")
        val ranked = MemoryRanker.rank(listOf(low, high), "   ", now, 5)
        assertEquals(2, ranked.size)
        assertEquals("high", ranked.first().entry.id)
    }
}
