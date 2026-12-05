package host.vorv.computer

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #15: capabilities() used to ask pythonStarted() twice and readinessError()
 * twice more, so a cold Python start ran twice and the list was built three
 * times. These tests count the questions, not the device behaviour.
 */
class ComputerProbeTest {

    @Test
    fun `capabilities asks each engine exactly once`() = runBlocking {
        var python = 0
        var forge = 0

        val caps = ComputerProbe.capabilities(
            askPython = { python++; true },
            askForge = { forge++; null },
        )

        assertEquals("python must be asked once", 1, python)
        assertEquals("the toolchain must be asked once", 1, forge)
        assertEquals(3, caps.size)
        assertTrue(caps.first { it.id == "python" }.ready)
    }

    @Test
    fun `a failed python start is reported once, in the capability`() = runBlocking {
        var python = 0
        val caps = ComputerProbe.capabilities(
            askPython = { python++; false },
            askForge = { "payload missing" },
        )

        assertEquals(1, python)
        val byId = caps.associateBy { it.id }
        assertEquals(false, byId.getValue("python").ready)
        assertEquals("interpreter failed to start", byId.getValue("python").detail)
        assertEquals("payload missing", byId.getValue("kotlin-patch").detail)
    }

    @Test
    fun `the readiness message is built from the list it is given`() {
        val broken = listOf(
            ComputerProbe.Capability("js", false, "no interpreter"),
            ComputerProbe.Capability("python", false, "interpreter failed to start"),
        )
        val message = ComputerProbe.readinessErrorOn(broken)
        assertTrue(message != null && message.contains("js — no interpreter"))
        assertTrue(message!!.contains("python — interpreter failed to start"))

        assertNull(ComputerProbe.readinessErrorOn(broken + ComputerProbe.Capability("js", true, "ok")))
    }
}
