package host.vorv.knowledge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The forget parser is deliberately narrow: only an imperative "forget ..."
 * names a statement to retire. Agreement, a question, and a request to
 * remember must not be read as deletion.
 */
class MemoryForgettingTest {

    @Test
    fun `an imperative forget names the statement in the operator's words`() {
        assertEquals(
            "the wifi password is hunter2",
            MemoryForgetting.parse("Forget that the wifi password is hunter2")!!.statement,
        )
        assertEquals(
            "the porch light timer",
            MemoryForgetting.parse("Please forget about the porch light timer.")!!.statement,
        )
        assertEquals(
            "the staging server is up",
            MemoryForgetting.parse("forget the staging server is up")!!.statement,
        )
    }

    @Test
    fun `a question is not a forget request`() {
        assertNull(MemoryForgetting.parse("Did you forget the wifi password?"))
        assertNull(MemoryForgetting.parse("Forget the wifi password?"))
    }

    @Test
    fun `a request to remember is not a request to forget`() {
        assertNull(MemoryForgetting.parse("Don't forget that the porch light is at 7:15pm"))
        assertNull(MemoryForgetting.parse("I forgot the wifi password already"))
    }

    @Test
    fun `a forget that names nothing resolvable is rejected`() {
        assertNull(MemoryForgetting.parse("Forget it."))
        assertNull(MemoryForgetting.parse("Forget that."))
        assertNull(MemoryForgetting.parse("forget please"))
    }
}
