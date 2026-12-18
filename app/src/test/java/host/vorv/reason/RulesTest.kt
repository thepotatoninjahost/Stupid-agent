package host.vorv.reason

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Piece 2: explicit terms and the bounded built-in rule set. */
class RulesTest {

    @Test
    fun `terms are canonical and stable`() {
        val a = Term.of("  The Spare Key ", "Is In", " the Red Drawer. ")
        val b = Term.of("spare key", "is in", "red drawer")
        assertEquals("spare key", a.subject)
        assertEquals("is-in", a.relation)
        assertEquals("red drawer", a.objectValue)
        assertEquals(a.key, b.key)
        assertEquals(a, b)
    }

    @Test
    fun `built-in transitivity covers location and containment`() {
        val ids = Rules.builtIn().map { it.id }.toSet()
        assertTrue(ids.contains("located-in-transitive"))
        assertTrue(ids.contains("part-of-transitive"))
        assertTrue(ids.contains("is-a-transitive"))
        assertTrue(ids.contains("owns-through-contains"))
    }

    @Test
    fun `a Horn rule states premises and conclusion explicitly`() {
        val rule = Rules.builtIn().first { it.id == "located-in-transitive" }
        assertEquals(2, rule.premises.size)
        assertEquals("located-in", rule.conclusion.relation)
        assertEquals("?x", rule.conclusion.subject)
        assertEquals("?z", rule.conclusion.objectValue)
    }

    @Test
    fun `unification binds rule variables and leaves constants fixed`() {
        val rule = Rules.builtIn().first { it.id == "owns-through-contains" }
        val bindings = Rules.unify(rule.conclusion, Atom("?who", "owns", "key"), emptyMap())
        assertTrue(bindings != null)
        val grounded = rule.premises.map { Rules.apply(it, bindings!!) }
        assertEquals("contains", grounded[1].relation)
        assertEquals("?who", grounded[0].subject)
    }
}
