package host.vorv.learn

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/** #62: a German phone must still write rows the parser can read. */
class SpeedRecordLocaleTest {

    @Test
    fun `a row written on a German phone uses a dot`() {
        val old = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY)
            val line = SpeedRecord.Row(1, "TINY", 12.3456, 1_700_000_000_000).line()
            assertTrue("the row must carry 12.346: $line", line.contains("12.346"))
            assertFalse("a comma would be unreadable to toDoubleOrNull: $line", line.contains("12,346"))
        } finally {
            Locale.setDefault(old)
        }
    }
}
