package host.vorv.knowledge

import host.vorv.data.entity.KnowledgeEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The loose matcher is the strict path's fallback, so its guards are the
 * contract: identifiers must match literally, a row must share a real content
 * word, and a boolean-operator query is not expanded.
 */
class MemoryLooseMatchTest {

    private fun entry(id: String, content: String, topic: String = "note") = KnowledgeEntry(
        id = id,
        topic = topic,
        content = content,
        source = "memory_write",
        citationType = "memory",
    )

    @Test
    fun `an identifier-shaped query word must match literally`() {
        val rows = listOf(
            entry("new", "The key is in new.keystore."),
            entry("old", "The key is in old.keystore."),
        )
        val hits = MemoryLooseMatch.candidates(rows, "key old.keystore", 5)
        assertEquals(listOf("old"), hits.map { it.id })
    }

    @Test
    fun `question words reach a premise that shares no complete term set`() {
        val rows = listOf(
            entry("owns", "Alice owns the bag."),
            entry("contains", "The bag contains the key."),
        )
        val hits = MemoryLooseMatch.candidates(rows, "who owns the key", 5)
        assertEquals(setOf("owns", "contains"), hits.map { it.id }.toSet())
    }

    @Test
    fun `an inflected premise word still matches the question's stem`() {
        val rows = listOf(
            entry("a", "A depends on B."),
            entry("c", "C depends on A."),
            entry("other", "The porch light is on."),
        )
        assertEquals(
            listOf("a", "c"),
            MemoryLooseMatch.candidates(rows, "dependency chain", 5).map { it.id },
        )
        assertEquals("depend", MemoryLooseMatch.stem("dependency"))
        assertEquals("depend", MemoryLooseMatch.stem("depends"))
    }

    @Test
    fun `a query of only stopwords matches nothing`() {
        val rows = listOf(entry("a", "The bag is in the car."))
        assertTrue(MemoryLooseMatch.candidates(rows, "the of it", 5).isEmpty())
    }

    @Test
    fun `a row sharing no content word is not a candidate`() {
        val rows = listOf(entry("a", "The porch light is on."))
        assertTrue(MemoryLooseMatch.candidates(rows, "garage code", 5).isEmpty())
    }

    @Test
    fun `an explicit boolean operator is left to the strict path`() {
        assertTrue(MemoryLooseMatch.hasExplicitOperator("porch OR light"))
        assertTrue(MemoryLooseMatch.hasExplicitOperator("cats and dogs"))
        assertTrue(MemoryLooseMatch.hasExplicitOperator("not the porch"))
        assertFalse(MemoryLooseMatch.hasExplicitOperator("who owns the key"))
        assertFalse(MemoryLooseMatch.hasExplicitOperator("dependency chain"))
    }

    @Test
    fun `limit is honoured`() {
        val rows = (1..5).map { entry("e$it", "The porch light number $it is on.") }
        assertEquals(2, MemoryLooseMatch.candidates(rows, "porch light", 2).size)
        assertTrue(MemoryLooseMatch.candidates(rows, "porch light", 0).isEmpty())
    }
}
