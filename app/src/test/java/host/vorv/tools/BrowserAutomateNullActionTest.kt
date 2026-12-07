package host.vorv.tools

import com.google.gson.JsonNull
import com.google.gson.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * A-12: `"action": null` used to throw UnsupportedOperationException out of
 * run(), before its try. Every browser argument now goes through
 * [browserArg], which reads JSON null as absent.
 *
 * Documented exception for the old tree: the helper did not exist there; this
 * pins the rule without driving a WebView on a non-main test thread.
 */
class BrowserAutomateNullActionTest {

    @Test
    fun `a null action reads as absent, not as a crash`() {
        val input = JsonObject().apply { add("action", JsonNull.INSTANCE) }
        assertNull(browserArg(input, "action"))
    }

    @Test
    fun `a real action is returned unchanged`() {
        val input = JsonObject().apply { addProperty("action", "load") }
        assertEquals("load", browserArg(input, "action"))
    }

    @Test
    fun `an absent member is also absent`() {
        assertNull(browserArg(JsonObject(), "action"))
    }
}
