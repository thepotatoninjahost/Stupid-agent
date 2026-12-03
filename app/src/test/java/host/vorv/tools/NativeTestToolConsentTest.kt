package host.vorv.tools

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #141 (code review, Phase 2): native_test installed an APK on the owner's
 * phone without asking. The question is now part of the path, and a missing
 * consent bridge is a refusal rather than an install.
 */
class NativeTestToolConsentTest {

    @Test
    fun `no consent bridge means nothing is installed`() = runBlocking {
        val refusal = installConsentRefusal(
            confirm = null,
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
        var shown = ""
        val refusal = installConsentRefusal(
            confirm = { message -> shown = message; false },
            pkg = "com.example.todo",
            apkRel = "build/outputs/app-debug.apk",
            bytes = 2_048,
        )
        assertNotNull(refusal)
        assertTrue(refusal!!.contains("did not approve"))
        assertTrue("the question names the app", shown.contains("com.example.todo"))
        assertTrue("the question names the APK", shown.contains("build/outputs/app-debug.apk"))
        assertTrue("the question says it will run", shown.contains("permissions"))
    }

    @Test
    fun `an approved install proceeds`() = runBlocking {
        var shown = ""
        val refusal = installConsentRefusal(
            confirm = { message -> shown = message; true },
            pkg = "com.example.todo",
            apkRel = "build/outputs/app-debug.apk",
            bytes = 2_048,
        )
        assertNull("approval clears the way", refusal)
        assertTrue("the owner is told the size", shown.contains("2 KB"))
    }
}
