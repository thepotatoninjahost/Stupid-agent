package host.vorv.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 0.9.91: a JavaScript result that never arrives is a failure.
 *
 * `WebView.evaluateJavascript` hands back the string "null" when the script
 * really returned null, and a Kotlin null when the script could not run at
 * all (the page is not loaded, the script threw, the WebView is gone). The
 * old code turned both into the string "null", so a broken page looked like
 * an empty answer and the model carried on with a fact it never got.
 */
class BrowserJsResult091Test {

    @Test
    fun `a missing result is a failure with a reason`() {
        val ex = runCatching { jsResultOrFail(null) }.exceptionOrNull()
        assertTrue("a missing result must fail: $ex", ex is IllegalStateException)
        val why = ex!!.message ?: ""
        assertTrue("the reason must say the script did not run: $why", why.contains("did not run"))
    }

    @Test
    fun `a real result is returned unchanged`() {
        assertEquals("CLICKED", jsResultOrFail("CLICKED"))
    }

    @Test
    fun `the string null is a real result and not a failure`() {
        // The script really returned null: the WebView says so with the
        // string "null". That is an answer, and it must not become a crash.
        assertEquals("null", jsResultOrFail("null"))
    }
}
