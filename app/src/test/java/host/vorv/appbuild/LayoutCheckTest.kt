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

    private val plan = AppPlan(
        name = "Study Buddy",
        slug = "study_buddy",
        screens = listOf(AppScreen("home", "Home"), AppScreen("subjects", "Subjects")),
        dataFields = listOf("title"),
        files = listOf("Screens.kt"),
    )

    @Test
    fun `a plain android layout with scaffold resources has no problems`() {
        val good = """
            <?xml version="1.0" encoding="utf-8"?>
            <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
                android:orientation="vertical" android:layout_width="match_parent"
                android:layout_height="match_parent" android:padding="16dp"
                android:background="@color/background">
                <TextView android:id="@+id/title" android:layout_width="wrap_content"
                    android:layout_height="wrap_content" android:text="@string/subjects_title"
                    android:textSize="@dimen/title_size"/>
                <EditText android:id="@+id/input_title" android:layout_width="match_parent"
                    android:layout_height="wrap_content" android:hint="title"/>
                <Button android:id="@+id/save" android:layout_width="wrap_content"
                    android:layout_height="wrap_content" android:text="@string/save"/>
                <LinearLayout android:id="@+id/list" android:layout_width="match_parent"
                    android:layout_height="0dp"/>
                <LinearLayout android:id="@+id/nav" android:layout_width="match_parent"
                    android:layout_height="wrap_content"/>
            </LinearLayout>
        """.trimIndent()
        assertTrue("unexpected problems: ${LayoutCheck.problems(good, plan)}", LayoutCheck.problems(good, plan).isEmpty())
    }

    @Test
    fun `a material layout names the views and resources this app does not have`() {
        val bad = """
            <androidx.constraintlayout.widget.ConstraintLayout
                xmlns:android="http://schemas.android.com/apk/res/android"
                xmlns:app="http://schemas.android.com/apk/res-auto"
                android:padding="@dimen/screen_margin">
                <TextView android:id="@+id/title" android:text="@string/focus_timer_title"
                    android:textColor="@color/on_background"
                    style="@style/TextAppearance.Material3.HeadlineMedium"/>
                <com.google.android.material.bottomnavigation.BottomNavigationView
                    android:id="@+id/nav" app:menu="@menu/bottom_nav_menu"/>
                <androidx.recyclerview.widget.RecyclerView
                    android:id="@+id/list" app:layout_constraintTop_toBottomOf="@id/title"/>
            </androidx.constraintlayout.widget.ConstraintLayout>
        """.trimIndent()
        val problems = LayoutCheck.problems(bad, plan).joinToString("\n")
        assertTrue("must name the library view: $problems", problems.contains("androidx.constraintlayout.widget.ConstraintLayout"))
        assertTrue("must name the material view: $problems", problems.contains("BottomNavigationView"))
        assertTrue("must name the missing dimen: $problems", problems.contains("@dimen/screen_margin"))
        assertTrue("must name the missing color: $problems", problems.contains("@color/on_background"))
        assertTrue("must name the missing style: $problems", problems.contains("@style/TextAppearance.Material3.HeadlineMedium"))
        assertTrue("must name the missing menu: $problems", problems.contains("@menu/bottom_nav_menu"))
        assertTrue("must name app attributes: $problems", problems.contains("app: attributes"))
    }

    @Test
    fun `a layout without the android namespace declaration is not valid XML`() {
        val bad = """
            <LinearLayout android:layout_width="match_parent" android:layout_height="match_parent">
                <TextView android:id="@+id/title" android:text="@string/home_title"/>
            </LinearLayout>
        """.trimIndent()
        val problems = LayoutCheck.problems(bad, plan)
        assertTrue("must refuse the layout as invalid XML: $problems",
            problems.any { it.contains("not valid XML") })
    }

    @Test
    fun `an attribute outside the android namespace and an unknown android attribute are named`() {
        val bad = """
            <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
                android:layout_width="match_parent" android:layout_height="match_parent">
                <ProgressBar style="@android:style/Widget.ProgressBar.Horizontal"
                    android:layout_marginHorizontal="8dp"
                    android:text="@android:string/ok"/>
            </LinearLayout>
        """.trimIndent()
        val problems = LayoutCheck.problems(bad, plan).joinToString("\n")
        assertTrue("must name the bare style attribute: $problems",
            problems.contains("attribute \"style\" is not in the android namespace"))
        assertTrue("must name the unknown attribute: $problems",
            problems.contains("android:layout_marginHorizontal is not an attribute"))
        assertTrue("must name the @android: reference: $problems",
            problems.contains("@android:style/Widget.ProgressBar.Horizontal is not available"))
        assertTrue("must name the @android: string reference: $problems",
            problems.contains("@android:string/ok is not available"))
    }
}
