package host.vorv.tools

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Order 8: the generated form stores every field as @+id/input_<name>, but an
 * empty EditText has no visible text (only a hint). The phone test's type step
 * must look the field up by its scaffold id, with the plain name as fallback.
 */
class NativeTestFieldLookupTest {

    @Test
    fun `a type step looks up the scaffold input id with text fallback`() {
        val lookup = NativeTestTool.typeLookupFor("host.vorv.app.expense_tracker", "title")
        assertEquals("host.vorv.app.expense_tracker:id/input_title", lookup.viewId)
        assertEquals("title", lookup.text)
        assertEquals(false, lookup.exact)
    }
}
