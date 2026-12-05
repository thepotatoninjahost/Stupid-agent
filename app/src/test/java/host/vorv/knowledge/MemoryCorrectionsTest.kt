package host.vorv.knowledge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins what counts as an explicit correction. A false positive here writes a
 * permanent wrong fact, so the negative cases are as important as the parsing.
 */
class MemoryCorrectionsTest {

    @Test
    fun `moved names the new value`() {
        val c = MemoryCorrections.parse("No — the deployment key moved to new.keystore")
        assertNotNull(c)
        assertEquals("The deployment key is new.keystore.", c!!.content)
        assertEquals("deployment key", c.targetQuery)
        assertNull(c.oldValue)
        assertTrue("a topic label is still produced", c.topic.isNotBlank())
    }

    @Test
    fun `actually restates a value`() {
        val c = MemoryCorrections.parse("Actually, the porch light timer is 8:15pm")
        assertNotNull(c)
        assertEquals("The porch light timer is 8:15pm.", c!!.content)
    }

    @Test
    fun `correction keeps the named old value`() {
        val c = MemoryCorrections.parse("Correction: the version is 0.9.37, not 0.9.36")
        assertNotNull(c)
        assertEquals("The version is 0.9.37.", c!!.content)
        assertEquals("0.9.36", c.oldValue)
    }

    @Test
    fun `not but is accepted without an opener only when concrete`() {
        val c = MemoryCorrections.parse("The port is not 8080, but 9090")
        assertNotNull(c)
        assertEquals("The port is 9090.", c!!.content)
        assertEquals("8080", c.oldValue)

        assertNull(
            "prose disagreement must not become a fact",
            MemoryCorrections.parse("It is not ready, but soon"),
        )
    }

    @Test
    fun `instead of keeps the operators shape and names the old value`() {
        val c = MemoryCorrections.parse("Use new.keystore instead of old.keystore")
        assertNotNull(c)
        assertEquals("Use new.keystore instead of old.keystore.", c!!.content)
        assertEquals("old.keystore", c.targetQuery)
    }

    @Test
    fun `agreement is not a correction`() {
        for (text in listOf(
            "No, that is wrong",
            "No, I don't think that is right",
            "No that's not right",
            "No, it is fine",
        )) {
            assertNull("'$text' names no new value", MemoryCorrections.parse(text))
        }
    }

    @Test
    fun `ordinary prose is not a correction`() {
        for (text in listOf(
            "I am trying to build it",
            "The porch light timer is 7:15pm",
            "No, the test failed again",
            "No, the porch light is not 7:15pm",
            "Remember that the porch light timer is set to 7:15pm",
        )) {
            assertNull("'$text' must stay an ordinary message", MemoryCorrections.parse(text))
        }
    }
}
