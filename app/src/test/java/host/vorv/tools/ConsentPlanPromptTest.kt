package host.vorv.tools

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonObject
import host.vorv.agent.ConsentDecision
import host.vorv.agent.ConsentRequest
import host.vorv.linux.LinuxSystem
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The owner's rule (docs/RULES.md): "A raw command with yes/no is useless to
 * him". Before anything that changes his phone or his app, he reads a PLAN in
 * plain words — what, why, what it touches, what can go wrong, how it will be
 * proved — and the raw command is folded away, not the thing he agrees to.
 *
 * The five lines are the MODEL's own tool input. If it writes none, the action
 * does not run: this test pins that, and that deny runs nothing and accept
 * runs the action exactly once.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class ConsentPlanPromptTest {

    private class FakeGuest : GuestShell {
        val calls = mutableListOf<String>()

        override fun isAvailable() = true

        override suspend fun run(
            command: String,
            timeoutMs: Long,
            binds: List<Pair<String, String>>,
            workDir: String,
        ): LinuxSystem.Shell {
            calls += command
            return LinuxSystem.Shell(0, "removed\n", null, false)
        }
    }

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val command = "rm -rf /root/build"

    @After
    fun clearSession() = SessionGrants.resetForTest()

    private fun plan() = JsonObject().apply {
        addProperty("what", "Delete the old build folder inside Vorv's Linux system.")
        addProperty("why", "The last build is stale and the next one must start clean.")
        addProperty("touches", "The folder /root/build inside the Linux system. No other folder.")
        addProperty("can_go_wrong", "If the path is wrong, a folder you still need is deleted.")
        addProperty("proof", "I will list /root afterwards and show that build is gone.")
    }

    private fun input(command: String, withPlan: Boolean = true) = JsonObject().apply {
        addProperty("command", command)
        if (withPlan) add("plan", plan())
    }

    private suspend fun ctx(onAsk: suspend (String) -> Boolean) =
        ToolContext(taskId = "t", iteration = 1, workspaceUri = null, confirm = onAsk)

    private val labels = listOf(
        "What I want to do:",
        "Why I want to do it:",
        "What it touches:",
        "What can go wrong:",
        "How I will prove it worked:",
    )

    @Test
    fun `a consent request shows the five plan lines and no raw command in the default view`() =
        runBlocking {
            val guest = FakeGuest()
            var shown = ""
            ShellTool(guest, context).run(input(command), ctx { shown = it; false })

            labels.forEach { label ->
                assertTrue("missing line '$label' in:\n$shown", shown.contains(label))
            }
            assertFalse(
                "the raw command must be folded away, not the question:\n$shown",
                shown.contains(command),
            )
        }

    @Test
    fun `a request with no plan lines from the model is refused and nothing runs`() = runBlocking {
        val guest = FakeGuest()
        var asked = 0
        val r = ShellTool(guest, context).run(input(command, withPlan = false), ctx { asked++; true })

        assertFalse("no plan means no action", r.ok)
        assertEquals("the owner must not be asked to approve an unexplained action", 0, asked)
        assertTrue(
            "the refusal must say it could not explain itself: ${r.error}",
            r.error!!.contains("could not explain"),
        )
        assertTrue(guest.calls.isEmpty())
    }

    @Test
    fun `deny runs nothing`() = runBlocking {
        val guest = FakeGuest()
        var asked = 0
        val r = ShellTool(guest, context).run(input(command), ctx { asked++; false })

        assertFalse(r.ok)
        assertEquals(1, asked)
        assertTrue("deny must say plainly that nothing ran: ${r.error}", r.error!!.contains("Nothing ran"))
        assertTrue(guest.calls.isEmpty())
    }

    @Test
    fun `the raw command is folded beside the plan, not inside the question`() = runBlocking {
        val guest = FakeGuest()
        var request: ConsentRequest? = null
        ShellTool(guest, context).run(
            input(command),
            ToolContext(
                taskId = "t", iteration = 1, workspaceUri = null,
                decidePlan = { r -> request = r; ConsentDecision.DENIED },
            ),
        )

        val shown = requireNotNull(request)
        assertEquals("the exact command", shown.rawLabel)
        assertEquals(command, shown.rawDetail)
        assertFalse("the raw command is not in the question", shown.message.contains(command))
        assertTrue(shown.message.contains("What I want to do:"))
    }

    @Test
    fun `accept runs the thing once`() = runBlocking {
        val guest = FakeGuest()
        var asked = 0
        val r = ShellTool(guest, context).run(input(command), ctx { asked++; true })

        assertTrue(r.ok)
        assertEquals("one question, one answer", 1, asked)
        assertEquals("run once, not twice", listOf(command), guest.calls)
    }
}
