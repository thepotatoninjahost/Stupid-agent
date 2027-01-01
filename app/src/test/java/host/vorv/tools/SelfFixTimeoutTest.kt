package host.vorv.tools

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The self-fix tool's own budget.
 *
 * #194 made it 10 minutes so it could fire before the task's 15-minute wall.
 * That wall is GONE: docs/RULES.md says the 5- and 15-minute time walls are
 * killed — "If i accept a plan then it should be able to take as many rounds
 * as it needs". So the tool's budget no longer has to hide under a task
 * wall; it has to cover the WORK.
 *
 * The healer itself is allowed 40 minutes per heal (three model + compile +
 * verify attempts) and a plan may hold up to three steps, each one a full
 * heal. A 10-minute tool budget was SHORTER than a single heal, so the kernel
 * killed the call while the healer was still compiling and the owner got
 * "Tool 'self_fix' timed out" instead of the healer's own answer. The rule
 * now: the tool's budget must cover every step of the longest plan.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class SelfFixTimeoutTest {

    private val app: Context get() = ApplicationProvider.getApplicationContext()

    /** What the healer allows one heal: 40 minutes. */
    private val healBudgetMs = 40 * 60_000L

    /** The most steps a plan may hold. */
    private val maxSteps = 3

    @Test
    fun `the self-fix tool can outlast a single heal`() {
        val timeout = SelfFixTool(app).timeoutMs
        assertTrue(
            "the tool's budget ($timeout) must outlast one heal ($healBudgetMs): " +
                "otherwise the kernel kills the call while the healer is still compiling",
            timeout > healBudgetMs,
        )
    }

    @Test
    fun `the self-fix tool can outlast the longest plan`() {
        val timeout = SelfFixTool(app).timeoutMs
        assertTrue(
            "the tool's budget ($timeout) must cover all $maxSteps steps of a plan " +
                "($maxSteps x $healBudgetMs)",
            timeout > maxSteps * healBudgetMs,
        )
    }

    @Test
    fun `there is no fifteen minute wall on a repair`() {
        val timeout = SelfFixTool(app).timeoutMs
        assertTrue(
            "docs/RULES.md kills the 5/15-minute walls: a repair has no such wall, got $timeout",
            timeout > 15 * 60_000L,
        )
    }
}
