package host.vorv.appbuild

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppJobPolicyTest {

    @Test
    fun `a passing build goes to the phone test`() {
        assertEquals(AppJobPolicy.Next.Test, AppJobPolicy.afterBuild(true, 1, null, 0))
    }

    @Test
    fun `a named failing file is repaired once`() {
        val next = AppJobPolicy.afterBuild(false, 1, "Screens.kt", 0)
        assertEquals(AppJobPolicy.Next.Repair("Screens.kt", 1), next)
    }

    @Test
    fun `three rewrites of one file stop the job and ask`() {
        val next = AppJobPolicy.afterBuild(false, 4, "Screens.kt", 3)
        assertTrue(next is AppJobPolicy.Next.AskOwner)
        assertTrue((next as AppJobPolicy.Next.AskOwner).question.contains("3 times"))
    }

    @Test
    fun `six builds stop the job even when each failure names a file`() {
        val next = AppJobPolicy.afterBuild(false, 6, "Screens.kt", 0)
        assertTrue(next is AppJobPolicy.Next.AskOwner)
        assertTrue((next as AppJobPolicy.Next.AskOwner).question.contains("6 builds"))
    }

    @Test
    fun `a failure with no named file asks instead of editing at random`() {
        val next = AppJobPolicy.afterBuild(false, 2, null, 0)
        assertTrue(next is AppJobPolicy.Next.AskOwner)
        assertTrue((next as AppJobPolicy.Next.AskOwner).question.contains("did not name a file"))
    }

    @Test
    fun `the plan may be asked for once more, not forever`() {
        assertTrue(AppJobPolicy.mayRetryPlan(1))
        assertTrue(!AppJobPolicy.mayRetryPlan(2))
    }

    @Test
    fun `the caps are the ones the owner was told`() {
        assertEquals(3, AppJobPolicy.MAX_REWRITES_PER_FILE)
        assertEquals(6, AppJobPolicy.MAX_BUILDS)
    }
}
