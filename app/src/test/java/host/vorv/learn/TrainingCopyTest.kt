package host.vorv.learn

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Code review finding 153.
 *
 * `enqueue` sets no constraints — WorkManager's own reference: "By default,
 * WorkRequests do not have any requirements and can run immediately" — yet the
 * class comment, `trainNow`'s note and the Brain screen all told the owner the
 * run waits for the phone to be "charging and cool". A tap on a low battery was
 * invited by a sentence the code did not honour.
 *
 * The claim these tests pin is about the words the owner reads, so the check is
 * on those words, not on a UI renderer.
 */
class TrainingCopyTest {

    private val main = listOf(File("src/main/java"), File("app/src/main/java"))
        .firstOrNull { it.isDirectory }
        ?: error("cannot find the Java sources from ${File(".").absolutePath}")

    private fun source(relative: String) = File(main, relative).readText()

    private val ownerFacing = listOf(
        "host/vorv/learn/TrainingWorker.kt",
        "host/vorv/AgentViewModel.kt",
        "host/vorv/ui/screen/BrainScreen.kt",
    )

    @Test
    fun `no training sentence promises a charger or a cool phone`() {
        val promises = listOf(
            "charging and cool",
            "when the phone is charging",
            "while the phone charges",
            "waits for the charger",
        )
        for (file in ownerFacing) {
            val text = source(file).lowercase()
            for (promise in promises) {
                assertFalse(
                    "$file tells the owner training waits for \"$promise\", " +
                        "but enqueue sets no charging or thermal constraint",
                    text.contains(promise),
                )
            }
        }
    }

    @Test
    fun `the note shown at a tap says it starts now and is allowed on battery`() {
        val note = source("host/vorv/AgentViewModel.kt")
            .lineSequence()
            .single { it.contains("brainNote = \"Training") }
        assertTrue(note, note.contains("starts now"))
        assertTrue(note, note.contains("allowed on battery"))
    }
}
