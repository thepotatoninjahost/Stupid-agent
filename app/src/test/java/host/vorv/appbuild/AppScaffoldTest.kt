package host.vorv.appbuild

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppScaffoldTest {

    private val plan = fiveScreenPlan()
    private val files = AppScaffold.files(plan).associate { it.name to it.text }

    @Test
    fun `app code writes the activity, the store and the manifest`() {
        val names = files.keys
        assertTrue(names.contains("Main.kt"))
        assertTrue(names.contains("Store.kt"))
        assertTrue(names.contains("AndroidManifest.xml"))
        assertTrue(names.contains("res/values/strings.xml"))
    }

    @Test
    fun `the activity is a real Activity that inflates a layout and calls the model's screens`() {
        val main = files.getValue("Main.kt")
        assertTrue(main.contains("class Main : Activity()"))
        assertTrue("the screen must be inflated from a layout", main.contains("R.layout.activity_home"))
        assertTrue(main.contains("Screens.show(this, \"home\", list, store.all())"))
        assertTrue(main.contains("setOnClickListener"))
    }

    @Test
    fun `the store is one file reloaded on every read`() {
        val store = files.getValue("Store.kt")
        assertTrue(store.contains("class Store(private val file: File)"))
        assertTrue("the store must not need Android, so a test can run it", !store.contains("android."))
        assertTrue(store.contains("fun all()"))
        assertTrue(store.contains("fun add("))
        assertTrue(store.contains("fun delete("))
        assertTrue(store.contains("data class Entry"))
    }

    @Test
    fun `the contract names every method and every label the test looks for`() {
        val spec = AppScaffold.spec(plan)
        assertTrue(spec.contains("fun show("))
        assertTrue(spec.contains("Button"))
        assertTrue(spec.contains("Nothing saved yet"))
        assertTrue(spec.contains("Entry(id: String, title: String, body: String)"))
        assertTrue(spec.contains("My notes"))
        assertTrue("the brief must say only the list is filled", spec.contains("Only fill `list`"))
    }

    @Test
    fun `every screen title from the plan is in the strings`() {
        val strings = files.getValue("res/values/strings.xml")
        for (title in plan.screens.map { it.title }) {
            assertTrue("strings.xml has no \"$title\"", strings.contains(title))
        }
    }

    @Test
    fun `the manifest declares every screen activity`() {
        val manifest = files.getValue("AndroidManifest.xml")
        assertEquals(plan.screens.size, Regex("<activity ").findAll(manifest).count())
        assertTrue(manifest.contains("host.vorv.app.Main"))
        assertTrue(manifest.contains("host.vorv.app.Extra1Activity"))
        assertTrue(manifest.contains("android.intent.category.LAUNCHER"))
    }
}
