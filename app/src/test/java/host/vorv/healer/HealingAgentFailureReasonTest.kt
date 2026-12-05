package host.vorv.healer

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import host.vorv.llm.Llm
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * #39/#40: a heal that never got an answer used to end with the contentless
 * "all 3 attempts failed" (a tool-use reply was flattened to its reasoning and
 * then rejected as "no code block"). The owner could not tell a model that
 * refused from one that was unreachable.
 *
 * #41: the diagnostic bundle used `getExternalFilesDir(null)` without a
 * fallback; when external storage is unavailable that is a RELATIVE path in the
 * process working directory, not app storage.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class HealingAgentFailureReasonTest {

    private val context: Application get() = ApplicationProvider.getApplicationContext()

    private class FakeLlm(
        private val answer: suspend () -> Llm.LlmResponse,
    ) : Llm {
        override suspend fun step(messages: List<Llm.Message>, tools: List<Llm.ToolSpec>) = answer()
        override val label = "fake"
        // Larger than any bundled source, so the healer's output-ceiling gate
        // is not what this test measures.
        override val maxOutputTokens = 200_000
    }

    private class NoExternalContext(base: Context) : ContextWrapper(base) {
        override fun getExternalFilesDir(type: String?): File? = null
    }

    private fun heal(agent: HealingAgent) = runBlocking {
        agent.modify(
            HealRequest(
                problem = "the shell tool loses the output of every command",
                targetClass = "host.vorv.tools.ShellTool",
            ),
            workspaceUri = "",
            onConsent = { null },
        )
    }

    @Test
    fun `a tool-call answer is named as the reason the heal failed`() {
        val agent = HealingAgent(
            context,
            FakeLlm { Llm.LlmResponse.ToolUse(emptyList(), "I would read a file first") },
        )
        val result = heal(agent)
        assertFalse(result.success)
        val error = result.error ?: ""
        assertTrue(error, error.contains("tool call"))
    }

    @Test
    fun `a model call that throws is named, not hidden behind three empty attempts`() {
        val agent = HealingAgent(context, FakeLlm { throw java.io.IOException("connection reset") })
        val result = heal(agent)
        assertFalse(result.success)
        val error = result.error ?: ""
        assertTrue(error, error.contains("model call failed"))
        assertTrue(error, error.contains("connection reset"))
    }

    @Test
    fun `a diagnostic bundle goes to app storage when external storage is gone`() = runBlocking {
        val agent = HealingAgent(NoExternalContext(context), FakeLlm { Llm.LlmResponse.Text("analysis", true) })
        val bundle = agent.produceDiagnosticBundle(
            stackTrace = "java.lang.RuntimeException: boom",
            bootTrace = "boot",
        )
        assertTrue(
            "bundle went to ${bundle.bundleDir.absolutePath}, outside app storage",
            bundle.bundleDir.absolutePath.startsWith(context.filesDir.absolutePath),
        )
        assertTrue(bundle.bundleDir.isDirectory)
    }
}
