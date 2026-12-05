package host.vorv.healer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** #38: a compilable answer must never be discarded because of its fence. */
class KotlinFenceTest {

    @Test
    fun `the kotlin tag is accepted`() {
        assertEquals("val a = 1", extractKotlinCode("intro\n```kotlin\nval a = 1\n```"))
    }

    @Test
    fun `the kt tag the local model emits is accepted`() {
        assertEquals("val a = 1", extractKotlinCode("```kt\nval a = 1\n```"))
    }

    @Test
    fun `an untagged fence is accepted`() {
        assertEquals("val a = 1", extractKotlinCode("```\nval a = 1\n```"))
    }

    @Test
    fun `a closing fence on the last code line is accepted`() {
        assertEquals("class A", extractKotlinCode("```kotlin\nclass A\n```"))
        assertEquals("class A", extractKotlinCode("```kt\nclass A```"))
    }

    @Test
    fun `windows line endings are accepted`() {
        assertEquals("val a = 1", extractKotlinCode("```kt\r\nval a = 1\r\n```"))
    }

    @Test
    fun `a non-kotlin fence is not a patch`() {
        assertNull(extractKotlinCode("```json\n{\"a\": 1}\n```"))
        assertNull(extractKotlinCode("```text\nhello\n```"))
    }

    @Test
    fun `prose without a fence is not a patch`() {
        assertNull(extractKotlinCode("class A { }"))
    }
}
