package host.vorv.reason

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The facade's extraction, multi-turn memory and tool evidence behaviour. */
class ReasoningCoreTest {

    @Test
    fun `user statements become canonical beliefs without hardcoded answers`() {
        val core = ReasoningCore()
        core.ingestUserMessage("Remember that the spare key is in the red drawer.", now = 1_000L)
        val b = core.store.get(Term.of("spare key", "located-in", "red drawer").key)
        assertTrue("expected extracted belief, store=${core.store.all()}", b != null)
        assertEquals(EvidenceSource.USER, b!!.evidence.single().source)
        assertTrue(core.query("Where is my spare key?", now = 1_000L) is InferenceResult.Proven)
    }

    @Test
    fun `multi-turn statement then correction changes the real answer`() {
        val core = ReasoningCore()
        core.ingestUserMessage("The spare key is in the red drawer.", now = 1_000L)
        val first = core.query("Where is the spare key?", now = 1_100L)
        assertEquals("red drawer", (first as InferenceResult.Proven).term.objectValue)

        core.ingestUserMessage("No, the spare key moved to the blue box.", now = 2_000L)
        val second = core.query("Where does the spare key live?", now = 2_100L)
        assertTrue(second.toString(), second is InferenceResult.Proven)
        assertEquals("blue box", (second as InferenceResult.Proven).term.objectValue)

        val old = core.store.get(Term.of("spare key", "located-in", "red drawer").key)!!
        assertTrue("old evidence stays visible", old.evidence.size == 2)
        assertTrue(old.truth.isContradictory)
    }

    @Test
    fun `verified tool output is stronger than a casual user assertion`() {
        val core = ReasoningCore()
        core.observeToolResult(
            toolName = "memory_write",
            inputJson = """{"topic":"server","content":"The server port is 8080."}""",
            output = "Stored memory: 'server' (id=abc12345)",
            ok = true,
            taskId = "t1",
            citationRef = "abc12345",
            now = 1_000L,
        )
        core.assert(Term.of("server port", "is", "9090"), EvidenceSource.USER, at = 2_000L)
        val q = core.query("What is the server port?", now = 2_100L)
        assertTrue(q.toString(), q is InferenceResult.Proven)
        assertEquals("8080", (q as InferenceResult.Proven).term.objectValue)
    }

    @Test
    fun `inference derives ownership across two stored facts`() {
        val core = ReasoningCore()
        core.ingestUserMessage("Alice owns the bag. The bag contains the key.", now = 1_000L)
        val q = core.query("Who owns the key?", now = 1_100L)
        assertTrue(q.toString(), q is InferenceResult.Proven)
        val p = q as InferenceResult.Proven
        assertEquals(Term.of("alice", "owns", "key"), p.term)
        assertEquals("owns-through-contains", (p.derivation as Derivation.Rule).ruleId)
    }

    @Test
    fun `working memory keeps the active beliefs for the current goal`() {
        val core = ReasoningCore()
        core.ingestUserMessage("The spare key is in the red drawer.", now = 1_000L)
        core.ingestUserMessage("The bicycle is in the shed.", now = 1_000L)
        val active = core.workingMemory.ranked("Where is the spare key?", 1_100L)
        assertEquals(Term.of("spare key", "located-in", "red drawer").key, active.first().key)
    }
}
