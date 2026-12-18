package host.vorv.reason

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Piece 3: the bounded, activation-ranked working memory. */
class WorkingMemoryTest {

    @Test
    fun `working memory never holds more than 64 beliefs`() {
        val now = 1_000_000L
        val wm = WorkingMemory(now = { now })
        for (i in 0 until 80) {
            wm.remember(Term.of("item$i", "located-in", "box$i"), salience = 0.2f + i * 0.01f, at = now)
        }
        assertEquals(WorkingMemory.MAX_ITEMS, wm.size)
        assertEquals(64, wm.items().size)
        // The 16 lowest activation items were evicted, never the newest strong ones.
        assertTrue(wm.items().any { it.term.subject == "item79" })
        assertTrue(wm.items().none { it.term.subject == "item0" })
    }

    @Test
    fun `activation is recency plus salience plus query overlap`() {
        val now = 1_000_000L
        val wm = WorkingMemory(now = { now })
        val item = wm.remember(Term.of("spare key", "located-in", "red drawer"), salience = 0.8f, at = now - 60_000)
        val expected = 0.5 * 0.5 + 0.3 * 0.8 + 0.2 * 1.0
        assertEquals(expected, wm.activation(item, "where is the spare key", now), 1e-6)
    }

    @Test
    fun `a query focus ranks matching beliefs above unrelated ones`() {
        val now = 1_000_000L
        val wm = WorkingMemory(now = { now })
        val unrelated = wm.remember(Term.of("bicycle", "located-in", "shed"), salience = 0.8f, at = now)
        val matching = wm.remember(Term.of("spare key", "located-in", "blue box"), salience = 0.8f, at = now)
        val ranked = wm.ranked("Where is the spare key?", now)
        assertEquals(matching.key, ranked.first().key)
        assertTrue(ranked.indexOfFirst { it.key == matching.key } < ranked.indexOfFirst { it.key == unrelated.key })
    }

    @Test
    fun `using a belief refreshes it and keeps working memory alive`() {
        val now = 1_000_000L
        val wm = WorkingMemory(now = { now })
        val t = Term.of("spare key", "located-in", "blue box")
        wm.remember(t, salience = 0.4f, at = now - 600_000)
        wm.touch(t, at = now)
        val item = wm.items().single { it.key == t.key }
        assertEquals(now, item.lastUsedAt)
        assertEquals(2, item.accessCount)
    }
}
