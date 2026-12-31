package host.vorv.tools

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import host.vorv.data.SecretsStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 0.9.93: the two repair tools had budgets smaller than their own workflows.
 *
 * `self_fix` had 2 calls per task, and a repair is a compile-and-verify
 * cycle: a patch that does not compile is refused and has to be written again.
 * `self_update` had 3, while its own documented workflow needs five calls
 * (status, read_source, push, check, install) — so `install`, the whole point
 * of the tool, could never run in one task.
 *
 * The cap exists to stop a confused model from looping; the kernel already
 * stops a model that keeps calling a spent tool (MAX_EXHAUSTED_CALLS), so the
 * budget only has to be wide enough for the job to finish.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class RepairBudgetTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private val secrets = SecretsStore(
        context,
        context.getSharedPreferences("repair-budget-test", Context.MODE_PRIVATE),
    )

    @Test
    fun `self_fix may be tried four times per task`() {
        assertEquals(4, SelfFixTool(context).maxCallsPerTask)
    }

    @Test
    fun `self_update may be called enough times for its own workflow`() {
        val budget = SelfUpdateTool(context, secrets).maxCallsPerTask
        assertTrue(
            "the tool's own workflow needs status, read_source, push, check, install " +
                "— five calls — so the budget must cover it, was $budget",
            budget >= 5,
        )
    }
}
