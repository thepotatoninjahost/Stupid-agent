package host.vorv.ui.screen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A-90: the Tools screen rendered every entry under "Ready" with a green READY
 * badge, even on a build without the Linux payload. These are the rules the
 * screen now reads.
 */
class ToolsScreenBadgeTest {

    @Test
    fun `shell and linux_run are not ready without the Linux system`() {
        for (tool in listOf("shell", "linux_run")) {
            val (badge, ready) = toolBadge(tool, linuxAvailable = false)
            assertFalse("$tool must not claim readiness", ready)
            assertEquals("NO SYSTEM", badge)
        }
    }

    @Test
    fun `shell and linux_run are ready when the Linux system is present`() {
        for (tool in listOf("shell", "linux_run")) {
            val (badge, ready) = toolBadge(tool, linuxAvailable = true)
            assertTrue(ready)
            assertEquals("READY", badge)
        }
    }

    @Test
    fun `shell and linux_run cannot run on an ARM-translated x86_64 phone`() {
        // Measured on the x86_64 emulator: proot aborts in ndk_translation
        // before the guest starts, so the badge must not say READY.
        for (tool in listOf("shell", "linux_run")) {
            val (badge, ready) = toolBadge(tool, linuxAvailable = true, linuxBlocked = true)
            assertFalse("$tool must not claim readiness under ARM translation", ready)
            assertEquals("CANNOT RUN", badge)
        }
    }

    @Test
    fun `a tool with no build-time system is ready`() {
        val (badge, ready) = toolBadge("file_read", linuxAvailable = false)
        assertTrue(ready)
        assertEquals("READY", badge)
    }
}
