package host.vorv.kernel

import host.vorv.knowledge.KnowledgeGraph
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v0.8.0 — pins the PROMPT contract of the knowledge web: the section is
 * labeled associative (never presented as linear history), nodes carry
 * citable ids, budgets are honest per engine, the single-operator rule and
 * cite-or-refuse are pinned in every non-empty section.
 */
class KnowledgePromptTest {

    private fun activation(
        nodes: List<KnowledgeGraph.Node>,
        edges: List<KnowledgeGraph.Edge> = emptyList(),
    ) = KnowledgeGraph.Activation(nodes, edges, nodes.associate { it.id to 1f })

    @Test
    fun `empty activation produces no section`() {
        assertEquals("", KnowledgePrompt.section(KnowledgeGraph.Activation(emptyList(), emptyList(), emptyMap()), null, false))
    }

    @Test
    fun `section is labeled associative and never claims to be history`() {
        val act = activation(listOf(KnowledgeGraph.Node("aaaaaaaa", "fact", "porch", "Porch light at 7:15pm", 0.9f, 2)))
        val s = KnowledgePrompt.section(act, "Ashley", localEngine = true)
        assertTrue(s.contains("[Knowledge web"))
        assertTrue(s.contains("associative memory"))
        assertTrue(s.contains("NOT a linear history"))
    }

    @Test
    fun `operator identity and honesty rules are pinned`() {
        val act = activation(listOf(KnowledgeGraph.Node("aaaaaaaa", "fact", "porch", "Porch light at 7:15pm", 0.9f, 2)))
        val withName = KnowledgePrompt.section(act, "Ashley", true)
        assertTrue(withName.contains("Single operator: Ashley"))
        assertTrue(withName.contains("cite evidence or say you don't know"))

        val noName = KnowledgePrompt.section(act, null, true)
        assertTrue(noName.contains("name is not yet learned"))
    }

    @Test
    fun `nodes render with citable short ids`() {
        val act = activation(
            listOf(
                KnowledgeGraph.Node("1234567890abcdef", "preference", "short-answers", "I prefer short answers", 0.8f, 1),
            )
        )
        val s = KnowledgePrompt.section(act, null, true)
        assertTrue("short id must appear for citation", s.contains("12345678"))
        assertTrue(s.contains("preference"))
        assertTrue(s.contains("I prefer short answers"))
    }

    @Test
    fun `lessons and questions stay out and memories print as plain sentences`() {
        val act = activation(
            listOf(
                KnowledgeGraph.Node(
                    "lesson01", "lesson", "kayak-stored",
                    "Task \"Where is my kayak stored?\" completed after 1 iteration(s), tools: no tools.",
                    0.9f, 0,
                ),
                KnowledgeGraph.Node(
                    "question", "correction", "kayak-stored",
                    "Where is my kayak stored?.", 0.95f, 0,
                ),
                KnowledgeGraph.Node(
                    "realfact", "fact", "kayak",
                    "My kayak is kept in the boathouse.", 0.9f, 0,
                ),
            ),
        )
        val s = KnowledgePrompt.section(act, null, false)
        assertFalse("a lesson node must not enter the prompt: $s", s.contains("Task \""))
        assertFalse("a stored question must not enter the prompt: $s", s.contains("Where is my kayak"))
        assertTrue(s.contains("My kayak is kept in the boathouse."))
        assertFalse(
            "the topic label must not be printed as a prefix to the fact: $s",
            s.contains("kayak: My kayak"),
        )
        assertFalse("the raw question topic must not appear: $s", s.contains("kayak-stored"))
    }

    @Test
    fun `edges render as typed weighted associations`() {
        val act = activation(
            listOf(
                KnowledgeGraph.Node("aaaaaaaa", "fact", "porch", "Porch light", 0.9f, 0),
                KnowledgeGraph.Node("bbbbbbbb", "fact", "routine", "Evening routine", 0.7f, 0),
            ),
            listOf(KnowledgeGraph.Edge("aaaaaaaa", "bbbbbbbb", "part-of", 0.75f)),
        )
        val s = KnowledgePrompt.section(act, null, true)
        assertTrue(s.contains("aaaaaaaa --part-of(0.75)--> bbbbbbbb"))
    }

    @Test
    fun `local engine budget cuts harder than cloud`() {
        // A-128: the old content made each line ~66 chars, so the NODE cap
        // bound and the 550/1600-char budgets were never the deciding limit.
        // These bodies are longer than maxNodeChars, so the char budget binds.
        val many = (1..20).map {
            KnowledgeGraph.Node("n$it", "fact", "topic number $it", "x".repeat(200), 0.6f, 0)
        }
        val act = activation(many)
        val local = KnowledgePrompt.section(act, null, true)
        val cloud = KnowledgePrompt.section(act, null, false)
        val count = { s: String -> Regex("(?m)^- ").findAll(s).count() }
        assertTrue("local node budget", count(local) <= 6)
        assertTrue("cloud node budget", count(cloud) <= 12)
        // 4 local lines (~137 chars each) fit 550; the 5th would exceed it.
        assertEquals("the 550-char budget must decide the local count", 4, count(local))
        // 8 cloud lines (~186 chars each) fit 1600; the 9th would exceed it.
        assertEquals("the 1600-char budget must decide the cloud count", 8, count(cloud))
        assertTrue(count(cloud) > count(local))
        assertTrue("omission must be announced", local.contains("omitted for budget"))
        assertTrue("cloud must also announce its omissions honestly", cloud.contains("omitted for budget"))
        // Local must omit at least as much as cloud: the tighter budget
        // never buys MORE nodes.
        assertTrue(
            "local must show no more nodes than cloud",
            count(local) <= count(cloud),
        )
    }

    @Test
    fun `long node content is honestly truncated at the per-engine limit`() {
        // A-128: a take(1) also passes a marker-only assertion. Put the 90th
        // character in and the 91st out for local; 160/161 for cloud.
        val localBody = "a".repeat(90) + "b".repeat(210)
        val local = KnowledgePrompt.section(
            activation(listOf(KnowledgeGraph.Node("aaaaaaaa", "fact", "long", localBody, 0.5f, 0))),
            null,
            true,
        )
        assertTrue(local.contains("…(truncated)"))
        assertTrue("the 90th local character must be present", local.contains("a".repeat(90)))
        assertTrue("the 91st local character must be gone", !local.contains("a".repeat(91)))

        val cloudBody = "c".repeat(160) + "d".repeat(200)
        val cloud = KnowledgePrompt.section(
            activation(listOf(KnowledgeGraph.Node("bbbbbbbb", "fact", "long", cloudBody, 0.5f, 0))),
            null,
            false,
        )
        assertTrue("the 160th cloud character must be present", cloud.contains("c".repeat(160)))
        assertTrue("the 161st cloud character must be gone", !cloud.contains("c".repeat(161)))
    }
}
