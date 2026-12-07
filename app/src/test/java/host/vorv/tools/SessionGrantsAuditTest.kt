package host.vorv.tools

import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.util.concurrent.atomic.AtomicReference

/**
 * A-85: `auditAutoRun` hand-escaped only backslash, quote and LF, so a command
 * containing a tab or a carriage return (both legal in a shell command) wrote
 * raw control characters into `Episode.detailsJson` — invalid JSON in a column
 * whose name promises an object. Gson now builds the object.
 */
class SessionGrantsAuditTest {

    @After
    fun reset() = SessionGrants.resetForTest()

    @Test
    fun `a tab and a carriage return still produce valid JSON`() = runBlocking {
        val captured = AtomicReference<String>()
        SessionGrants.auditSink = { _, _, details -> captured.set(details) }

        val command = "printf 'a\tb'\recho done"
        SessionGrants.auditAutoRun(command)

        // Gson's parser is lenient about raw control characters, so parse alone
        // would accept the old text. JSON requires \\t and \\r escapes.
        assertFalse("raw control characters are not valid JSON", captured.get().contains("\t"))
        assertFalse("raw control characters are not valid JSON", captured.get().contains("\r"))
        val obj = JsonParser.parseString(captured.get()).asJsonObject
        assertEquals("the complete command must survive the round trip", command, obj.get("command").asString)
        assertEquals(1, obj.get("n").asInt)
    }
}
