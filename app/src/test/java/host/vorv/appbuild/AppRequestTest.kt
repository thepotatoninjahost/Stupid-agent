package host.vorv.appbuild

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppRequestTest {

    @Test
    fun `a plain one-sentence request starts the job`() {
        assertTrue(AppRequest.isAppRequest("Build me an app called Notes with three screens"))
        assertTrue(AppRequest.isAppRequest("make an android app for my shopping list"))
    }

    @Test
    fun `a question never starts a job`() {
        assertFalse(AppRequest.isAppRequest("How do I build an app?"))
        assertFalse(AppRequest.isAppRequest("Can you build an app"))
    }

    @Test
    fun `an ordinary message never starts a job`() {
        assertFalse(AppRequest.isAppRequest("build the project in the folder"))
        assertFalse(AppRequest.isAppRequest("hello"))
        assertFalse(AppRequest.isAppRequest(""))
    }

    @Test
    fun `a message that only mentions an app stays with the kernel`() {
        assertFalse(AppRequest.isAppRequest("read this app's code and tell me what it does"))
        assertFalse(AppRequest.isAppRequest("read this app code and tell me what it does"))
    }

    @Test
    fun `a clear request to build a named app starts the job`() {
        assertTrue(AppRequest.isAppRequest("build me a calculator app"))
    }
}
