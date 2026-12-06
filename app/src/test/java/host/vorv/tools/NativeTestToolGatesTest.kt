package host.vorv.tools

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #142/#143/#144: native_test's step gates, pinned as plain functions.
 *
 * #142: `assert_not_text` used an 800 ms window and passed the moment the text
 * was not drawn yet. Absence now has to hold for the whole step budget.
 * #143: a permission sheet or another system dialog in front of the app was
 * recorded as "likely crashed". A system dialog is not a crash.
 * #144: the step list was unbounded, so a long plan was killed by the tool
 * timeout half-way through instead of being refused up front.
 *
 * Proof note (#82/#85 precedent): #142 and #143 are only reachable inside the
 * step loop, which needs an installed APK, a live accessibility service and a
 * device screen; the old code has no seam at that point, so these cases pin
 * the extracted rule directly rather than failing on the old loop. #144 does
 * have a behavioural proof: see NativeTestToolPlanTest, which drives run() and
 * fails on the old code with the later accessibility sentence instead.
 */
class NativeTestToolGatesTest {

    @Test
    fun `a text that appears during the budget fails the absence check`() = runTest {
        var snapshots = 0
        val absent = absentForWholeBudget("Saved", 700) {
            snapshots++
            // Absent on the first frame, drawn by the second: exactly the
            // screen that has not finished rendering, which the old 800 ms
            // check would sometimes pass and sometimes miss.
            if (snapshots >= 2) listOf("Saved") else emptyList()
        }
        assertFalse("a late appearance must fail assert_not_text", absent)
    }

    @Test
    fun `an absence that holds for the whole budget passes`() = runTest {
        val absent = absentForWholeBudget("Saved", 700) { listOf("Cancel", "Continue") }
        assertTrue(absent)
    }

    @Test
    fun `a system dialog in front is not a crash`() {
        for (pkg in listOf(
            "android",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.android.systemui",
            "com.android.packageinstaller",
        )) {
            assertTrue("$pkg draws a system dialog, not a crash", isSystemDialogPackage(pkg))
        }
        assertFalse("the app under test is not a dialog", isSystemDialogPackage("com.example.todo"))
        assertFalse("another user app is not a dialog", isSystemDialogPackage("com.example.other"))
        assertFalse("no foreground is not a dialog", isSystemDialogPackage(null))
    }

    @Test
    fun `a step plan that cannot fit the call is refused up front`() {
        assertNull("three ordinary steps fit", stepsBudgetRefusal(3, 18_000))
        val refusal = stepsBudgetRefusal(40, 40 * 30_000L)
        assertNotNull("40 steps at up to 30 s cannot fit 180 s", refusal)
        assertTrue("must say how to fix it: $refusal", refusal!!.contains("Split"))
        assertTrue("must say nothing was installed: $refusal", refusal.contains("nothing was installed"))
    }

    @Test
    fun `a step budget is read null-safely and clamped like the runner uses it`() {
        val sixSeconds = com.google.gson.JsonObject()
        assertNull(sixSeconds.get("timeout_ms"))
        assertTrue(stepBudgetMs(sixSeconds) == 6_000L)
        val explicitNull = com.google.gson.JsonObject().apply {
            add("timeout_ms", com.google.gson.JsonNull.INSTANCE)
        }
        assertTrue(stepBudgetMs(explicitNull) == 6_000L)
        val tooBig = com.google.gson.JsonObject().apply { addProperty("timeout_ms", 90_000) }
        assertTrue(stepBudgetMs(tooBig) == 30_000L)
    }
}
