package host.vorv.tools

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * native_test with zero steps proves nothing, so it must refuse instead of
 * reporting a run where the app merely opened.
 *
 * The refusal runs before the accessibility gate, so this case is red on the
 * old code (which answers with the accessibility sentence) without a phone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class NativeTestEmptyStepsTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()

    @Test
    fun `empty steps are refused before anything is installed`() = runBlocking {
        val input = JsonObject().apply {
            addProperty("project", "todo")
            addProperty("apk", "app.apk")
            add("steps", JsonArray())
        }
        val result = NativeTestTool(context).run(
            input,
            ToolContext(taskId = "empty-steps", iteration = 1, workspaceUri = null),
        )
        assertFalse("zero steps must never pass", result.ok)
        val error = result.error.orEmpty()
        assertTrue("must say the steps list is empty: $error", error.contains("steps is empty"))
        assertTrue("must say nothing was installed or tested: $error", error.contains("Nothing was installed or tested"))
        assertFalse("must not reach the accessibility gate: $error", error.contains("Vorv app testing"))
    }
}
