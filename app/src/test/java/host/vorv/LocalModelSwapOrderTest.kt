package host.vorv

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Code review finding 167.
 *
 * `setLocalModel` saved the chosen id BEFORE `swapModel`. When the swap was
 * refused because a task was running, the saved selection already pointed at a
 * model that was never loaded, and the next send built from it.
 *
 * The claim is about the order of two calls in one function, so the check is on
 * that order: a saved selection may only follow a swap the repository accepted.
 * (A full AgentViewModel costs a database, a model repository and its own boot
 * work; constructing one in a unit test writes into the files later tests use,
 * so this pins the ordering directly instead.)
 */
class LocalModelSwapOrderTest {

    private val main = listOf(File("src/main/java"), File("app/src/main/java"))
        .firstOrNull { it.isDirectory }
        ?: error("cannot find the Java sources from ${File(".").absolutePath}")

    @Test
    fun `the saved model is written only after the swap was accepted`() {
        val source = File(main, "host/vorv/AgentViewModel.kt").readText()
        val start = source.indexOf("fun setLocalModel(")
        assertTrue("setLocalModel must exist", start >= 0)
        val end = source.indexOf("\n    fun setWorkspaceUri", start)
        assertTrue("the function's end must be findable", end > start)
        val body = source.substring(start, end)

        val swap = body.indexOf("modelRepository.swapModel(choice)")
        val save = body.indexOf("prefs.setLocalModelId(id)")
        assertTrue("the swap call must be in setLocalModel", swap >= 0)
        assertTrue("the saved selection must be in setLocalModel", save >= 0)
        assertTrue(
            "the saved model must not move before the repository accepted the swap: " +
                "a refusal left the preference pointing at a model that was never loaded",
            save > swap,
        )
    }
}
