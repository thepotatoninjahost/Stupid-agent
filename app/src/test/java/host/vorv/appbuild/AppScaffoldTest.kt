package host.vorv.appbuild

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppScaffoldTest {

    private val plan = AppPlan(
        name = "Notes",
        slug = "notes",
        screens = listOf(
            AppScreen("home", "My notes"),
            AppScreen("add", "New note"),
            AppScreen("detail", "One note"),
        ),
        dataFields = listOf("title", "body"),
        files = listOf("Screens.kt"),
    )

    @Test
    fun `app code writes exactly the two owned files`() {
        val files = AppScaffold.files(plan).map { it.name }
        assertEquals(listOf("Main.kt", "Store.kt"), files)
    }

    @Test
    fun `the activity is a real Activity with the plan's titles`() {
        val main = AppScaffold.files(plan).first { it.name == "Main.kt" }.text
        assertTrue(main.contains("class Main : Activity()"))
        assertTrue(main.contains("\"My notes\""))
        assertTrue(main.contains("\"New note\""))
        assertTrue(main.contains("\"One note\""))
        assertTrue(main.contains("TextView(this)"))
        assertTrue(main.contains("Screens.home"))
        assertTrue(main.contains("Screens.add"))
        assertTrue(main.contains("Screens.detail"))
    }

    @Test
    fun `the store is one JSON file reloaded on every read`() {
        val store = AppScaffold.files(plan).first { it.name == "Store.kt" }.text
        assertTrue(store.contains("notes.json"))
        assertTrue(store.contains("JSONArray"))
        assertTrue(store.contains("fun all()"))
        assertTrue(store.contains("fun add("))
        assertTrue(store.contains("fun delete("))
        assertTrue(store.contains("data class Note"))
    }

    @Test
    fun `the contract names every method and every label the test looks for`() {
        val spec = AppScaffold.spec(plan)
        assertTrue(spec.contains("fun home("))
        assertTrue(spec.contains("fun add("))
        assertTrue(spec.contains("fun detail("))
        assertTrue(spec.contains("Button"))
        assertTrue(spec.contains("EditText"))
        assertTrue(spec.contains("hint exactly \"Title\""))
        assertTrue(spec.contains("hint exactly \"Body\""))
        assertTrue(spec.contains("text exactly \"Save\""))
        assertTrue(spec.contains("text exactly \"Delete\""))
        assertTrue(spec.contains("My notes"))
    }
}
