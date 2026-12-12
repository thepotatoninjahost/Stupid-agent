package host.vorv.linux

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The owner asked for one plain line: running or stopped, and where the home is.
 * These tests pin that wording and the real path it carries.
 */
class LinuxStatusTextTest {

    private val home = "/data/user/0/host.vorv/files/linux/home"

    @Test
    fun `not set up reads stopped, says so, and names where home will be`() {
        val line = LinuxSystem.statusText(provisioned = false, running = false, homePath = home)
        assertTrue("must say stopped: $line", line.contains("stopped"))
        assertTrue("must say it is not set up: $line", line.contains("not set up"))
        assertTrue("must name the real home path: $line", line.contains(home))
    }

    @Test
    fun `running reads running and names the real home path`() {
        val line = LinuxSystem.statusText(provisioned = true, running = true, homePath = home)
        assertTrue("must say running: $line", line.contains("running"))
        assertTrue("must name the real home path: $line", line.contains(home))
        assertFalse("a running system is not reported as stopped: $line", line.contains("stopped"))
    }

    @Test
    fun `stopped after setup names the home and says the next command starts it`() {
        val line = LinuxSystem.statusText(provisioned = true, running = false, homePath = home)
        assertTrue("must say stopped: $line", line.contains("stopped"))
        assertTrue("must name the real home path: $line", line.contains(home))
        assertTrue("must say the next command starts it: $line", line.contains("next command"))
    }
}
