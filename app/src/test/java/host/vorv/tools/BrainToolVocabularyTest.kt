package host.vorv.tools

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonObject
import host.vorv.brain.CharBrain
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * #137: training on text with one character the saved vocabulary did not have
 * silently built a fresh model and saved it over the trained weights. The
 * claim pinned here: the weights already learned survive a vocabulary that has
 * to grow.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class BrainToolVocabularyTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val brainFile get() = File(context.filesDir, "brain/brain.txt")

    @Before
    fun clearBrain() {
        File(context.filesDir, "brain").deleteRecursively()
    }

    @Test
    fun `training on unseen characters keeps the weights already learned`() = runBlocking {
        val first = "abcabcabcabc"
        val before = CharBrain(CharBrain.vocabularyOf(first))
        before.train(first, steps = 30, seed = 6)
        before.save(brainFile)
        val learned = before.params[before.vocab.indexOf('a') * CharBrain.DIM].data

        // The second text uses only characters the first model has never seen,
        // so its vocabulary cannot represent it as it stands.
        val result = BrainTool(context).run(
            JsonObject().apply {
                addProperty("action", "train")
                addProperty("text", "xyzxyzxyzxyz")
                addProperty("steps", 10)
            },
            ToolContext(taskId = "brain-vocab-test", iteration = 0, workspaceUri = null),
        )

        assertTrue("training must succeed: ${result.error}", result.ok)
        val after = CharBrain.load(brainFile)
        assertTrue("the brain must load", after != null)
        assertTrue(
            "the old characters must still be in the vocabulary: ${after!!.vocab}",
            after.vocab.containsAll(listOf('\u0000', 'a', 'b', 'c', 'x', 'y', 'z')),
        )
        assertEquals(
            "a weight learned before the vocabulary grew must not be replaced by a fresh model",
            learned,
            after.params[after.vocab.indexOf('a') * CharBrain.DIM].data,
            0.0,
        )
        assertTrue(
            "the tool must say it kept the old weights: ${result.output}",
            result.output.contains("kept the saved weights"),
        )
    }
}
