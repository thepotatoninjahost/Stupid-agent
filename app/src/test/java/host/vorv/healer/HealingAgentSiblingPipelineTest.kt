package host.vorv.healer

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import host.vorv.llm.Llm
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * #37, at the level the owner meets it: the heal loop, not just the helper.
 *
 * The owner approved `FileReadTool`. The model answers with a compilable
 * `FileTools.kt` in which `FileWriteTool` also changed; before the gate that
 * rewrite went to the compiler, and a successful compile would have shipped a
 * change nobody approved. The loop must refuse it and say which class moved.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class HealingAgentSiblingPipelineTest {

    private val context: Application get() = ApplicationProvider.getApplicationContext()

    private class FakeLlm(private val answer: String) : Llm {
        override suspend fun step(messages: List<Llm.Message>, tools: List<Llm.ToolSpec>) =
            Llm.LlmResponse.Text(answer, true)
        override val label = "fake"
        override val maxOutputTokens = 200_000
    }

    @Test
    fun `the real heal loop refuses a rewrite that changes an unapproved class`() {
        val source = context.assets.open("source/host/vorv/tools/FileTools.kt")
            .bufferedReader().use { it.readText() }
        val changed = source.replace(
            "override val name = \"file_write\"",
            "override val name = \"file_write_changed\"",
        )
        assertNotEquals("the fixture change must actually change the file", source, changed)

        val agent = HealingAgent(context, FakeLlm("```kotlin\n$changed\n```"))
        val result = runBlocking {
            agent.modify(
                HealRequest(
                    problem = "the read tool fails on an empty path",
                    targetClass = "host.vorv.tools.FileReadTool",
                ),
                workspaceUri = "",
                onConsent = { null },
            )
        }
        assertFalse(result.success)
        val error = result.error ?: ""
        assertTrue(error, error.contains("outside that class"))
        assertTrue(error, error.contains("FileWriteTool"))
    }
}
