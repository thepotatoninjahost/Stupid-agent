package host.vorv.healer

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * #47: the exit-history query used to swallow every failure into an empty
 * list, so DeathEvidence told the owner "Android kept no exit record" when the
 * truth was "the history could not be read".
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class NativeCrashHistoryQueryTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `an API failure is reported as unavailable, not as an empty history`() {
        val history = NativeCrashHistory.query(context) { _, _, _ ->
            throw SecurityException("denied")
        }

        assertTrue("no exits can be produced from a failed query", history.exits.isEmpty())
        assertNotNull("the failure must not be swallowed", history.failure)
        assertTrue(
            "the failure names the platform error: ${history.failure}",
            history.failure!!.contains("SecurityException"),
        )
    }
}
