package host.vorv.tools

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonObject
import host.vorv.data.SecretsStore
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 0.9.96: `self_update` was limited to 3 calls per task, and EVERY call
 * spent the budget — including the ones that change nothing.
 *
 * The tool's own workflow is status, read_source, push, check, install. With
 * one shared counter of 3, a model that read the source and checked the
 * build's progress had nothing left for the push, and the install never ran.
 *
 * The budget exists to stop a model repeating a MUTATING call. A read
 * changes nothing, so it must not spend it; `push` and `install` do change
 * something and must.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class SelfUpdateRateLimit096Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val secrets = SecretsStore(
        context,
        context.getSharedPreferences("selfupdate-rate-096", Context.MODE_PRIVATE),
    )

    private fun tool() = SelfUpdateTool(context, secrets)

    private fun call(action: String) = JsonObject().apply {
        addProperty("action", action)
    }

    @Test
    fun `reading does not spend the budget`() {
        val tool = tool()
        for (action in listOf("status", "read_source", "check")) {
            assertTrue(
                "'$action' only reads and must not spend the mutating budget",
                tool.exemptFromRateLimit(call(action)),
            )
        }
    }

    @Test
    fun `changing something does spend the budget`() {
        val tool = tool()
        for (action in listOf("push", "install")) {
            assertFalse(
                "'$action' changes the repository or the phone and must be budgeted",
                tool.exemptFromRateLimit(call(action)),
            )
        }
    }

    @Test
    fun `a missing action is the read-only default`() {
        assertTrue(
            "the default action is 'status', which only reads",
            tool().exemptFromRateLimit(JsonObject()),
        )
    }

    @Test
    fun `the budget covers the tool's own workflow`() {
        assertTrue(
            "the workflow needs status, read_source, push, check and install",
            tool().maxCallsPerTask >= 5,
        )
    }
}
