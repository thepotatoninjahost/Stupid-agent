package host.vorv.tools

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 0.9.54 real screen: python_exec returned {"ok":false,"output":""} with no
 * error field on the x86_64 emulator (arm64 Python runtime under translation),
 * so the chat said only "Done. python_exec returned: ..." and gave no reason.
 */
class PythonSilentFailureTest {

    @Test
    fun `a failed run without an error text still explains itself`() {
        val reason = pythonFailureReason(ok = false, stderr = "")
        assertNotNull("ok=false may never reach the owner with no reason", reason)
        assertTrue(reason!!.contains("failed"))
        assertTrue(reason.contains("no error message"))
    }

    @Test
    fun `a failed run carries stderr when the sandbox wrote one`() {
        val reason = pythonFailureReason(ok = false, stderr = "Traceback: boom")
        assertTrue(reason!!.contains("Traceback: boom"))
    }

    @Test
    fun `a successful run has no failure reason`() {
        assertNull(pythonFailureReason(ok = true, stderr = "warning only"))
    }
}
