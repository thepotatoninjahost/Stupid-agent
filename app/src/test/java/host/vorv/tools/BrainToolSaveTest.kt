package host.vorv.tools

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonObject
import host.vorv.brain.CharBrain
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * #138: `brain.train` called `brain.save(brainFile)` straight at the live file.
 * The claim pinned here is the tool's own: when the save cannot be published,
 * the tool says so and the weights already on disk are untouched.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class BrainToolSaveTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val brainFile get() = File(context.filesDir, "brain/brain.txt")

    @Before
    fun clearBrain() {
        File(context.filesDir, "brain").deleteRecursively()
    }

    @Test
    fun `a save that cannot be published leaves the trained brain and says so`() = runBlocking {
        val text = "vorv writes the code and the code runs. "
        val before = CharBrain(CharBrain.vocabularyOf(text))
        before.train(text + text, steps = 30, seed = 2)
        before.save(brainFile)
        val onDisk = before.params.map { it.data }

        // Occupy the staging path so the new copy cannot be published. The
        // file the next run loads must not be opened for writing.
        assertTrue(File(brainFile.parentFile, "brain.txt.next").mkdirs())

        val result = BrainTool(context).run(
            JsonObject().apply {
                addProperty("action", "train")
                addProperty("text", text + "vorv")
                addProperty("steps", 10)
            },
            ToolContext(taskId = "brain-save-test", iteration = 0, workspaceUri = null),
        )

        assertFalse("the tool must not report a save it could not publish: ${result.output}", result.ok)
        assertTrue(
            "the failure must say the old brain is unchanged: ${result.error}",
            result.error?.contains("unchanged") == true,
        )
        val after = CharBrain.load(brainFile)
        assertTrue("the brain on disk must still load", after != null)
        assertEquals(before.vocab, after!!.vocab)
        assertEquals("no trained weight may be lost", onDisk, after.params.map { it.data })
    }
}
