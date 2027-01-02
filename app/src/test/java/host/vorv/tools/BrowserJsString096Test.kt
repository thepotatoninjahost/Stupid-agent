package host.vorv.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 0.9.96: `browser_automate` could load a page and could not read it.
 *
 * `WebView.evaluateJavascript` hands back a JSON-ENCODED value: a string
 * answer arrives QUOTED (`"NOT_FOUND"`, `""`). The tool compared the RAW
 * JSON, so:
 *  - `extracted == "NOT_FOUND"` was never true — the value was `"NOT_FOUND"`
 *    WITH the quotes — so a missing selector was handed back to the model as
 *    the literal text `"NOT_FOUND"`;
 *  - `extracted.isBlank()` was never true for an empty page (an empty string
 *    arrives as `""`), so the DOM-settle wait was dead code and the tool
 *    answered success with an EMPTY output.
 */
class BrowserJsString096Test {

    @Test
    fun `a quoted string is unwrapped`() {
        assertEquals("NOT_FOUND", jsString("\"NOT_FOUND\""))
    }

    @Test
    fun `an empty string is unwrapped to blank`() {
        assertEquals("", jsString("\"\""))
        assertTrue("an empty page must read as blank", jsString("\"\"").isBlank())
    }

    @Test
    fun `a number is left alone`() {
        assertEquals("42", jsString("42"))
    }

    @Test
    fun `a null result is left alone`() {
        assertEquals("null", jsString("null"))
    }

    @Test
    fun `quotes and newlines inside the string are unescaped`() {
        assertEquals("he said \"hi\"\nthere", jsString("\"he said \\\"hi\\\"\\nthere\""))
    }

    @Test
    fun `a value that is not JSON at all is returned unchanged`() {
        assertEquals("CLICKED", jsString("CLICKED"))
    }
}
