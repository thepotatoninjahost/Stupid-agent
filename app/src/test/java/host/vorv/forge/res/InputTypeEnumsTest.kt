package host.vorv.forge.res

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Order 8: layouts use android:inputType values such as numberDecimal and
 * date. If the compiler does not map them to Android's integer flags, the
 * value is stored as text and EditText crashes when the screen opens with
 * NumberFormatException.
 */
class InputTypeEnumsTest {

    @Test
    fun `common inputType names compile to Android integer flags`() {
        val input = AndroidAttrs.enums["inputType"].orEmpty()
        assertEquals("text", 0x00000001, input["text"])
        assertEquals("number", 0x00000002, input["number"])
        assertEquals("numberSigned", 0x00001002, input["numberSigned"])
        assertEquals("numberDecimal", 0x00002002, input["numberDecimal"])
        assertEquals("phone", 0x00000003, input["phone"])
        assertEquals("date", 0x00000014, input["date"])
        assertEquals("time", 0x00000024, input["time"])
    }
}
