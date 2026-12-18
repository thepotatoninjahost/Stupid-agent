package host.vorv.reason

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Piece 4: append-only evidence, correction, retraction and negation.
 * Revision must change the answer without deleting the old evidence row.
 */
class EvidenceRevisionTest {

    @Test
    fun `a correction adds negative evidence to the old belief and positive to the new`() {
        val core = ReasoningCore()
        val oldTerm = core.assert(Term.of("key", "located-in", "red drawer"), EvidenceSource.USER).term
        core.ingestUserMessage("No, the key moved to the blue box.", now = 2_000L)

        val old = core.store.get(oldTerm.key)!!
        assertEquals("the old evidence row stays appended", 2, old.evidence.size)
        assertEquals(1, old.evidence.count { !it.negated })
        assertEquals(1, old.evidence.count { it.negated })
        assertEquals(2.4, old.truth.negative, 1e-6)

        val new = core.store.get(Term.of("key", "located-in", "blue box").key)!!
        assertEquals(2.4, new.truth.positive, 1e-6)
        assertEquals(0.0, new.truth.negative, 1e-6)

        val answer = core.query("Where is the key?", now = 2_000L)
        assertTrue(answer.toString(), answer is InferenceResult.Proven)
        assertEquals(Term.of("key", "located-in", "blue box"), (answer as InferenceResult.Proven).term)
        assertTrue(answer.derivation.evidenceIds.isNotEmpty())
    }

    @Test
    fun `repeating an assertion raises confidence without creating a duplicate belief`() {
        val core = ReasoningCore()
        val term = Term.of("port", "is", "8080")
        val first = core.assert(term, EvidenceSource.USER)
        val second = core.assert(term, EvidenceSource.USER)
        assertEquals(1, core.store.all().size)
        assertEquals(2, second.evidence.size)
        assertTrue(second.truth.confidence > first.truth.confidence)
    }

    @Test
    fun `retraction removes evidence and leaves the belief unknown, not deleted`() {
        val core = ReasoningCore()
        val belief = core.assert(Term.of("key", "located-in", "red drawer"), EvidenceSource.USER)
        val evidenceId = belief.evidence.single().id
        val after = core.retract(belief.term, evidenceId, now = 3_000L)!!
        assertNotNull("the belief row stays for audit", core.store.get(belief.term.key))
        assertEquals(1, after.evidence.size)
        assertNotNull("evidence is marked retracted, not erased", after.evidence.single().retractedAt)
        assertEquals(0.0, after.truth.total, 1e-9)
        assertTrue(core.query("Where is the key?") is InferenceResult.Unknown)
    }

    @Test
    fun `explicit negation is distinct from no evidence`() {
        val core = ReasoningCore()
        core.ingestUserMessage("The key is not in old.keystore.", now = 1_000L)
        val q = core.query("Is the key in old.keystore?", now = 1_000L)
        assertTrue("expected an explicit negative answer, got $q", q is InferenceResult.Negated)
        assertTrue(core.query("Is the key in new.keystore?") is InferenceResult.Unknown)
    }

    @Test
    fun `contradictory evidence returns unknown with both sides visible`() {
        val core = ReasoningCore()
        core.assert(Term.of("flag", "is", "on"), EvidenceSource.USER)
        core.assert(Term.of("flag", "is", "off"), EvidenceSource.USER)
        val q = core.query("What is the flag?")
        assertTrue(q.toString(), q is InferenceResult.Unknown)
        assertTrue((q as InferenceResult.Unknown).reason.contains("contradictory"))
    }

    @Test
    fun `tool evidence outweighs a newer casual assertion`() {
        val core = ReasoningCore()
        core.assert(Term.of("port", "is", "8080"), EvidenceSource.TOOL, weight = 0.9, at = 1_000L)
        core.assert(Term.of("port", "is", "9090"), EvidenceSource.USER, weight = 0.6, at = 2_000L)
        val q = core.query("What is the port?")
        assertTrue(q.toString(), q is InferenceResult.Proven)
        assertEquals("8080", (q as InferenceResult.Proven).term.objectValue)
    }
}
