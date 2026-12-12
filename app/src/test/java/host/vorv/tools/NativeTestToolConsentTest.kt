package host.vorv.tools

import com.google.gson.JsonObject
import host.vorv.agent.ConsentDecision
import host.vorv.agent.ConsentPlan
import host.vorv.agent.ConsentRequest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #141 (code review, Phase 2): native_test installed an APK on the owner's
 * phone without asking. The question is now part of the path, and a missing
 * consent bridge is a refusal rather than an install.
 *
 * docs/RULES.md (consent): the question is the model's five plan lines; the
 * exact app and APK are folded beside them. A call with no plan installs
 * nothing.
 */
class NativeTestToolConsentTest {

    private fun plan() = ConsentPlan(
        what = "Install the app you built.",
        why = "Open it and tap through the steps you asked for.",
        touches = "The app list on this phone; nothing else.",
        canGoWrong = "The app can crash or ask for permissions it wants.",
        proof = "Every test step is reported pass or fail, and the app opens.",
    )

    private fun planJson() = JsonObject().apply {
        addProperty("what", plan().what)
        addProperty("why", plan().why)
        addProperty("touches", plan().touches)
        addProperty("can_go_wrong", plan().canGoWrong)
        addProperty("proof", plan().proof)
    }

    private fun ctx(
        decidePlan: (suspend (ConsentRequest) -> ConsentDecision)? = null,
    ) = ToolContext(taskId = "t", iteration = 1, workspaceUri = null, decidePlan = decidePlan)

    @Test
    fun `no consent bridge means nothing is installed`() = runBlocking {
        val refusal = installConsentRefusal(
            ctx = ctx(decidePlan = null),
            plan = plan(),
            pkg = "com.example.todo",
            apkRel = "build/outputs/app-debug.apk",
            bytes = 2_048,
        )
        assertNotNull("must fail closed", refusal)
        assertTrue(refusal!!.contains("without asking"))
        assertTrue(refusal.contains("com.example.todo"))
    }

    @Test
    fun `a declined install names the app and installs nothing`() = runBlocking {
        var shown: ConsentRequest? = null
        val refusal = installConsentRefusal(
            ctx = ctx(decidePlan = { request -> shown = request; ConsentDecision.DENIED }),
            plan = plan(),
            pkg = "com.example.todo",
            apkRel = "build/outputs/app-debug.apk",
            bytes = 2_048,
        )
        assertNotNull(refusal)
        assertTrue(refusal!!.contains("did not approve"))
        val request = requireNotNull(shown)
        assertTrue("the question is the plan", request.message.contains("What I want to do:"))
        assertTrue("the app is named in the folded detail", request.rawDetail.contains("com.example.todo"))
        assertTrue("the APK is named", request.rawDetail.contains("build/outputs/app-debug.apk"))
        assertTrue("it says the app will run", request.rawDetail.contains("permissions"))
    }

    @Test
    fun `an approved install proceeds`() = runBlocking {
        var shown: ConsentRequest? = null
        val refusal = installConsentRefusal(
            ctx = ctx(decidePlan = { request -> shown = request; ConsentDecision.ALLOWED }),
            plan = plan(),
            pkg = "com.example.todo",
            apkRel = "build/outputs/app-debug.apk",
            bytes = 2_048,
        )
        assertNull("approval clears the way", refusal)
        assertTrue("the owner is told the size", requireNotNull(shown).rawDetail.contains("2 KB"))
    }

    @Test
    fun `a call with no plan installs nothing and asks nobody`() = runBlocking {
        var asked = 0
        val refusal = installConsentRefusal(
            ctx = ctx(decidePlan = { asked++; ConsentDecision.ALLOWED }),
            plan = ConsentPlan.parse(JsonObject().apply { add("plan", JsonObject()) }),
            pkg = "com.example.todo",
            apkRel = "build/outputs/app-debug.apk",
            bytes = 2_048,
        )
        assertNotNull(refusal)
        assertTrue("it says it could not explain", refusal!!.contains("could not explain"))
        assertTrue("nobody was asked", asked == 0)
    }
}
