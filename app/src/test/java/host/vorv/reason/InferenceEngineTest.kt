package host.vorv.reason

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Piece 5: bounded backward chaining with a proof tree. */
class InferenceEngineTest {

    private fun core(vararg facts: Pair<Term, Double>): ReasoningCore {
        val c = ReasoningCore()
        for ((term, weight) in facts) c.assert(term, EvidenceSource.TOOL, weight = weight, at = 1_000L)
        return c
    }

    @Test
    fun `location transitivity derives a place never stored directly`() {
        val c = core(
            Term.of("key", "located-in", "bag") to 0.9,
            Term.of("bag", "located-in", "car") to 0.9,
        )
        val q = c.query("Where is the key?")
        assertTrue(q.toString(), q is InferenceResult.Proven)
        val p = q as InferenceResult.Proven
        assertEquals(Term.of("key", "located-in", "car"), p.term)
        assertTrue(p.derivation is Derivation.Rule)
        val rule = p.derivation as Derivation.Rule
        assertEquals("located-in-transitive", rule.ruleId)
        assertEquals(2, rule.premises.size)
        assertEquals(2, rule.evidenceIds.distinct().size)
    }

    @Test
    fun `owner of a container owns its contents`() {
        val c = core(
            Term.of("alice", "owns", "bag") to 0.6,
            Term.of("bag", "contains", "key") to 0.6,
        )
        val q = c.query("Who owns the key?")
        assertTrue(q.toString(), q is InferenceResult.Proven)
        val p = q as InferenceResult.Proven
        assertEquals(Term.of("alice", "owns", "key"), p.term)
        assertEquals("owns-through-contains", (p.derivation as Derivation.Rule).ruleId)
    }

    @Test
    fun `a cycle terminates and a too-deep chain returns unknown with the bound named`() {
        val cycle = core(
            Term.of("a", "located-in", "b") to 0.9,
            Term.of("b", "located-in", "a") to 0.9,
        )
        assertTrue(cycle.query("Where are a?") is InferenceResult.Proven)

        val chain = ReasoningCore()
        for (i in 0..13) {
            chain.assert(Term.of("node$i", "located-in", "node${i + 1}"), EvidenceSource.TOOL, weight = 0.9)
        }
        val q = chain.query("Where is node0?")
        assertTrue(q.toString(), q is InferenceResult.Unknown)
        assertTrue((q as InferenceResult.Unknown).reason.contains("depth"))
    }

    @Test
    fun `a retracted premise invalidates the derived answer`() {
        val c = core(
            Term.of("alice", "owns", "bag") to 0.6,
            Term.of("bag", "contains", "key") to 0.6,
        )
        assertTrue(c.query("Who owns the key?") is InferenceResult.Proven)
        val premise = c.store.get(Term.of("bag", "contains", "key").key)!!
        c.retract(premise.term, premise.evidence.single().id)
        val q = c.query("Who owns the key?")
        assertTrue(q.toString(), q is InferenceResult.Unknown)
    }

    @Test
    fun `explicit negation is returned as negative proof`() {
        val c = ReasoningCore()
        c.ingestUserMessage("The key is not in old.keystore.")
        val q = c.query("Is the key in old.keystore?")
        assertTrue(q.toString(), q is InferenceResult.Negated)
        val n = q as InferenceResult.Negated
        assertEquals(Term.of("key", "located-in", "old.keystore"), n.term)
        assertTrue(n.derivation.evidenceIds.isNotEmpty())
    }

    @Test
    fun `a query over one thousand beliefs stays fast and bounded`() {
        val c = ReasoningCore()
        for (i in 0 until 1000) {
            c.assert(Term.of("distractor$i", "located-in", "place$i"), EvidenceSource.USER)
        }
        c.assert(Term.of("target", "located-in", "quiet room"), EvidenceSource.USER)
        val started = System.nanoTime()
        val q = c.query("Where is target?")
        val elapsedMs = (System.nanoTime() - started) / 1_000_000.0
        assertTrue(q is InferenceResult.Proven)
        assertEquals("quiet room", (q as InferenceResult.Proven).term.objectValue)
        assertTrue("query took $elapsedMs ms", elapsedMs < 50.0)
    }
}
