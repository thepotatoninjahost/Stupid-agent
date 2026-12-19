package host.vorv.tools

import com.google.gson.JsonObject
import host.vorv.linux.LinuxSystem
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * docs/RULES.md rule 14 / old review finding 74: a build with no Linux system
 * must refuse linux_run before asking the owner for consent.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class LinuxRunToolAvailabilityTest {

    private class MissingGuest : GuestShell {
        val calls = mutableListOf<String>()
        override fun isAvailable() = false
        override suspend fun run(
            command: String,
            timeoutMs: Long,
            binds: List<Pair<String, String>>,
            workDir: String,
        ): LinuxSystem.Shell {
            calls += command
            return LinuxSystem.Shell(0, "ran\n", null, false)
        }
    }

    private fun input() = JsonObject().apply {
        addProperty("command", "uname -a")
        add(host.vorv.agent.ConsentPlan.FIELD, JsonObject().apply {
            addProperty("what", "Check the kernel.")
            addProperty("why", "The owner asked.")
            addProperty("touches", "Nothing.")
            addProperty("can_go_wrong", "Nothing.")
            addProperty("proof", "uname prints a name.")
        })
    }

    @Test
    fun `an unavailable guest fails without asking for consent`() = runBlocking {
        val guest = MissingGuest()
        var asked = false
        val ctx = ToolContext(
            taskId = "t", iteration = 1, workspaceUri = null,
            confirm = { asked = true; true },
        )

        val result = LinuxRunTool(guest).run(input(), ctx)

        assertFalse(result.ok)
        assertFalse("the owner must not be asked to approve a command that cannot run", asked)
        assertTrue(guest.calls.isEmpty())
        assertTrue(
            "the error must say the Linux system is absent: ${result.error}",
            result.error.orEmpty().contains("no Linux system", ignoreCase = true),
        )
    }
}
