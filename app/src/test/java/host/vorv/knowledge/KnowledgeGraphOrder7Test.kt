package host.vorv.knowledge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ORDER 7 — fixes supported by Mr.Zedmin's research files:
 *
 * - hybrid seeding fuses word and meaning evidence instead of max() dropping
 *   one channel (02-ai #8 RAG, 02-ai #89 MEGA-RAG, 05-memory #88 D-MVE-Hash);
 * - hub fan-in dampening (synaptic scaling / lateral inhibition) so a node
 *   with many links does not drown a specific neighbour (04-brain-inspired-ai
 *   #70, 03-human-brain #88, 01-knowledge-webs #95, #77);
 * - relation weights fade with age on read, without deleting the edge
 *   (05-memory #26 MemoryBank, 05-memory #25 Generative Agents,
 *   03-human-brain #94).
 */
class KnowledgeGraphOrder7Test {

    private fun node(id: String, topic: String, content: String, salience: Float = 0.5f) =
        KnowledgeGraph.Node(id, "fact", topic, content, salience, 0)

    @Test
    fun `word and meaning evidence fuse instead of one replacing the other`() {
        val nodes = listOf(
            node("a-word", "harbor", "harbor", salience = 0.5f),
            node("z-both", "harbor", "harbor", salience = 0.5f),
        )
        // Both notes match the word equally; only z-both is also near in meaning.
        val nearness = mapOf("z-both" to 0.8f)
        val act = KnowledgeGraph.activate("harbor", nodes, emptyList(), nearness = nearness)
        assertTrue("both notes must wake", act.nodes.size == 2)
        assertEquals(
            "the note found by BOTH word and meaning must outrank the word-only note",
            "z-both",
            act.nodes.first().id,
        )
        assertTrue(
            "hybrid wake must be higher than the word-only wake",
            act.scores.getValue("z-both") > act.scores.getValue("a-word"),
        )
    }

    @Test
    fun `a many-link hub does not drown a specific neighbour`() {
        val nodes = buildList {
            add(node("seed", "alpha", "alpha topic words here", salience = 1f))
            add(node("z-specific", "specific", "specific note", salience = 0.5f))
            add(node("a-hub", "hub", "hub note", salience = 0.5f))
            repeat(8) { i ->
                add(node("filler$i", "filler$i", "filler content $i", salience = 0.5f))
            }
        }
        val edges = buildList {
            add(KnowledgeGraph.Edge("seed", "z-specific", "related", 1f))
            add(KnowledgeGraph.Edge("seed", "a-hub", "related", 1f))
            repeat(8) { i ->
                add(KnowledgeGraph.Edge("a-hub", "filler$i", "related", 1f))
            }
        }
        val act = KnowledgeGraph.activate("alpha topic words", nodes, edges, maxNodes = 20, maxEdges = 30)
        assertTrue(
            "specific neighbour (${act.scores["z-specific"]}) must outrank " +
                "many-link hub (${act.scores["a-hub"]})",
            act.scores.getValue("z-specific") > act.scores.getValue("a-hub"),
        )
        val order = act.nodes.map { it.id }
        assertTrue(
            "z-specific ($order) must rank before a-hub",
            order.indexOf("z-specific") < order.indexOf("a-hub"),
        )
    }

    @Test
    fun `relation paths fade old edges without deleting them`() {
        val day = 86_400_000L
        val now = 200L * day
        val edges = listOf(
            KnowledgeGraph.Edge("seed", "fresh", "related", 0.8f, ts = now - day),
            KnowledgeGraph.Edge("seed", "old", "related", 0.8f, ts = now - 120L * day),
        )
        val paths = KnowledgeGraph.relationPaths(listOf("seed"), edges, now = now).associateBy { it.nodeId }
        val fresh = paths.getValue("fresh")
        val old = paths.getValue("old")
        assertTrue("old edge must still be reachable", old.hops == 1)
        assertTrue(
            "fresh weight ${fresh.weight} must exceed faded old weight ${old.weight}",
            fresh.weight > old.weight,
        )
        assertTrue(
            "fading must weaken, not erase: ${old.weight}",
            old.weight >= 0.8f * 0.2f - 1e-4f,
        )
    }

    @Test
    fun `activation spreading fades old edges without deleting them`() {
        val day = 86_400_000L
        val now = 200L * day
        val nodes = listOf(
            node("seed", "alpha", "alpha topic words here", salience = 1f),
            node("fresh", "fresh", "fresh content", salience = 0.5f),
            node("old", "old", "old content", salience = 0.5f),
        )
        val edges = listOf(
            KnowledgeGraph.Edge("seed", "fresh", "related", 0.8f, ts = now - day),
            KnowledgeGraph.Edge("seed", "old", "related", 0.8f, ts = now - 120L * day),
        )
        val act = KnowledgeGraph.activate("alpha topic words", nodes, edges, now = now)
        assertTrue(
            "fresh spread ${act.scores["fresh"]} must exceed faded spread ${act.scores["old"]}",
            act.scores.getValue("fresh") > act.scores.getValue("old"),
        )
        assertTrue(
            "the old edge must still wake its neighbour",
            act.scores.getValue("old") > 0.1f,
        )
    }
}
