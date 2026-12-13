package host.vorv.appbuild

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LayoutCheckTest {

    private val layout = """
        <?xml version="1.0" encoding="utf-8"?>
        <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
            android:layout_width="match_parent"
            android:layout_height="match_parent">
            <TextView android:id="@+id/title" android:layout_width="wrap_content"
                android:layout_height="wrap_content"/>
            <LinearLayout android:id="@+id/list" android:layout_width="match_parent"
                android:layout_height="wrap_content"/>
            <Button android:id="@+id/add" android:layout_width="wrap_content"
                android:layout_height="wrap_content"/>
        </LinearLayout>
    """.trimIndent()

    @Test
    fun `ids are the names declared with plus id`() {
        assertEquals(setOf("title", "list", "add"), LayoutCheck.ids(layout))
    }

    @Test
    fun `a required id that is missing is named`() {
        val missing = LayoutCheck.missing(layout, listOf("list", "save"))
        assertEquals(listOf("save"), missing)
    }

    @Test
    fun `a layout with every id has nothing missing`() {
        assertTrue(LayoutCheck.missing(layout, listOf("list", "add")).isEmpty())
    }

    @Test
    fun `a layout that is not XML declares nothing`() {
        assertTrue(LayoutCheck.ids("not xml at all").isEmpty())
    }
}
