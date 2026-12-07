package host.vorv.healer

import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * A planned fix is only honest if the plan's fate is readable afterwards: what
 * the owner was asked, what they answered, and which steps actually ran.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class PlanStoreTest {

    private val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()

    private fun plan(id: String = "plan-test-1") = FixPlan(
        id = id,
        title = "Repair the crash in NotifyTool",
        problem = "NotifyTool crashes when the title is empty",
        steps = listOf(FixStep(1, "host.vorv.tools.NotifyTool", "Guard the empty title.")),
    )

    @Test
    fun `two plans proposed in the same millisecond do not replace each other`() {
        val a = PlanStore.newId(1_700_000_000_000)
        val b = PlanStore.newId(1_700_000_000_000)
        assertNotEquals("the id is the filename: a collision overwrites the first plan", a, b)
        PlanStore.save(ctx, plan(a))
        PlanStore.save(ctx, plan(b))
        assertNotNull(PlanStore.read(ctx, a))
        assertNotNull(PlanStore.read(ctx, b))
    }

    @Test
    fun `a saved plan starts proposed with pending steps`() {
        assertNotNull(PlanStore.save(ctx, plan()))
        assertEquals("proposed", PlanStore.status(ctx, "plan-test-1"))
        val step = PlanStore.read(ctx, "plan-test-1")!!
            .getAsJsonArray("steps")[0].asJsonObject
        assertEquals("pending", step.get("status").asString)
    }

    @Test
    fun `a denied plan is kept on disk with the reason`() {
        PlanStore.save(ctx, plan("plan-test-2"))
        assertTrue(PlanStore.decide(ctx, "plan-test-2", approved = false, note = "owner denied the plan"))
        val doc = PlanStore.read(ctx, "plan-test-2")
        assertEquals("denied", doc!!.get("status").asString)
        assertEquals("owner denied the plan", doc.get("note").asString)
        assertTrue(
            "the denial must be visible to the agent, not silently dropped",
            PlanStore.list(ctx).any { it.contains("plan-test-2") && it.contains("denied") },
        )
    }

    @Test
    fun `a step records its outcome and the patch it produced`() {
        PlanStore.save(ctx, plan("plan-test-3"))
        PlanStore.decide(ctx, "plan-test-3", approved = true)
        PlanStore.recordStep(ctx, "plan-test-3", 1, "patched", "plan-1", null)
        val step = PlanStore.read(ctx, "plan-test-3")!!
            .getAsJsonArray("steps")[0].asJsonObject
        assertEquals("patched", step.get("status").asString)
        assertEquals("plan-1", step.get("patch_id").asString)
        // A-122: the read-back line counts what the producer writes.
        assertTrue(
            "a patched step must count as done: ${PlanStore.list(ctx)}",
            PlanStore.list(ctx).any { it.contains("plan-test-3") && it.contains("1/1 step(s) applied") },
        )
    }

    @Test
    fun `deciding an unknown plan changes nothing and says so`() {
        assertEquals(false, PlanStore.decide(ctx, "plan-does-not-exist", approved = true))
        assertNull(PlanStore.status(ctx, "plan-does-not-exist"))
    }

    /**
     * The claim: an answer that is not on disk is reported as a refusal, so a
     * caller has something to stop on instead of executing an unapproved plan.
     */
    @Test
    fun `an approval that cannot be recorded is a refusal, not a pass`() {
        val refusal = PlanStore.requireDecision(ctx, "plan-missing", approved = true)
        assertNotNull("an unrecorded approval must not read as success", refusal)
        assertTrue(refusal!!.contains("NOT recorded"))
        assertNull(PlanStore.status(ctx, "plan-missing"))
    }

    @Test
    fun `a recorded approval is a pass`() {
        PlanStore.save(ctx, plan("plan-gate"))
        assertNull(PlanStore.requireDecision(ctx, "plan-gate", approved = true))
        assertEquals("approved", PlanStore.status(ctx, "plan-gate"))
    }

    /**
     * The claim: a plan file is replaced by one rename, so a reader that opened
     * the proposed document never sees it change — a kill cannot leave
     * unparseable JSON where the owner's answer should be. An in-place
     * `writeText` fails this: it truncates the same file the reader holds.
     */
    @Test
    fun `a decision is published in one rename, so a reader never sees a torn plan`() {
        PlanStore.save(ctx, plan("plan-atomic"))
        val file = File(PlanStore.dir(ctx), "plan-atomic.json")
        val before = file.inputStream()
        try {
            assertTrue(PlanStore.decide(ctx, "plan-atomic", approved = true))
            val seen = before.bufferedReader().readText()
            assertEquals("proposed", JsonParser.parseString(seen).asJsonObject["status"].asString)
        } finally {
            before.close()
        }
        assertEquals("approved", PlanStore.status(ctx, "plan-atomic"))
    }
}
