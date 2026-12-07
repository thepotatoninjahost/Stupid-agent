package host.vorv.tools

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * #194: the tool's timeout was exactly the local task's 15 minutes, so its own
 * limit could never fire — the kernel killed the task first and the owner got
 * no answer from the tool. Staying below the task budget is the fix.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class SelfFixTimeoutTest {

    private val app: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun `the self-fix tool gives up before the task budget does`() {
        val timeout = SelfFixTool(app).timeoutMs
        assertTrue(
            "a 15-minute tool timeout can never fire inside a 15-minute task: $timeout",
            timeout < 15 * 60_000L,
        )
        assertTrue("but it must still allow model load and a compile", timeout >= 10 * 60_000L)
    }
}
