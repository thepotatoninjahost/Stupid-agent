package host.vorv.appbuild

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The scaffold writes real resources, one layout per screen, one activity per
 * screen, a generated manifest, and an adaptive icon — and its store can run
 * on a plain JVM, which is what makes a real process-death test possible.
 */
class AppScaffoldMultiScreenTest {

    private val plan = fiveScreenPlan()
    private val identity = AppIdentity.Identity("host.vorv.app.notes", "Notes")
    private val files: Map<String, String> =
        AppScaffold.files(plan, identity).associate { it.name to it.text }

    @Test
    fun `every screen gets its own layout and its own activity`() {
        val layouts = listOf(
            "activity_home.xml", "activity_add.xml", "activity_detail.xml",
            "activity_extra_1.xml", "activity_extra_2.xml",
        )
        for (layout in layouts) {
            assertTrue("no layout $layout", files.containsKey("res/layout/$layout"))
        }
        for (activity in listOf("Main.kt", "AddActivity.kt", "DetailActivity.kt", "Extra1Activity.kt", "Extra2Activity.kt")) {
            assertTrue("no activity $activity", files.containsKey(activity))
        }
        assertTrue(files.getValue("Main.kt").contains("R.layout.activity_home"))
        assertTrue(files.getValue("AddActivity.kt").contains("R.layout.activity_add"))
        assertTrue(files.getValue("DetailActivity.kt").contains("R.layout.activity_detail"))
        assertTrue(files.getValue("Extra1Activity.kt").contains("R.layout.activity_extra_1"))
        assertTrue(files.getValue("Extra2Activity.kt").contains("R.layout.activity_extra_2"))
    }

    @Test
    fun `every activity inflates its layout and binds the views the layout declares`() {
        assertTrue(files.getValue("Main.kt").contains("findViewById<LinearLayout>(R.id.list)"))
        assertTrue(files.getValue("Main.kt").contains("findViewById<LinearLayout>(R.id.nav)"))
        assertTrue(files.getValue("AddActivity.kt").contains("findViewById<EditText>(R.id.input_title)"))
        assertTrue(files.getValue("AddActivity.kt").contains("findViewById<EditText>(R.id.input_body)"))
        assertTrue(files.getValue("AddActivity.kt").contains("findViewById<Button>(R.id.save)"))
        assertTrue(files.getValue("Extra1Activity.kt").contains("findViewById<Button>(R.id.back)"))
        assertTrue(files.getValue("Store.kt").contains("fun add(title: String, body: String)"))
    }

    @Test
    fun `navigation opens every other screen and back returns`() {
        val main = files.getValue("Main.kt")
        assertTrue("the launcher must open an extra screen", main.contains("Extra1Activity::class.java"))
        assertTrue("the launcher must start the screen activity", main.contains("startActivity(Intent(this, screen))"))
        val extra = files.getValue("Extra1Activity.kt")
        assertTrue("the extra screen must close on Back", extra.contains("findViewById<Button>(R.id.back).setOnClickListener { finish() }"))
        assertTrue("the form must save through the store", extra.contains("store.add(field0.text.toString(), field1.text.toString())"))
    }

    @Test
    fun `states are written to the store so a relaunch can read them back`() {
        assertTrue(files.getValue("Main.kt").contains("markOpened"))
        assertTrue(files.getValue("Extra1Activity.kt").contains("markOpened"))
        assertTrue(files.getValue("Store.kt").contains("fun lastOpened()"))
    }

    @Test
    fun `the manifest is generated with every activity and the icon`() {
        val manifest = files.getValue("AndroidManifest.xml")
        assertEquals("five activities must be declared", 5, Regex("<activity ").findAll(manifest).count())
        assertTrue(manifest.contains("android.intent.action.MAIN"))
        assertTrue(manifest.contains("android.intent.category.LAUNCHER"))
        assertTrue(manifest.contains("@mipmap/ic_launcher"))
        assertTrue(manifest.contains("@style/AppTheme"))
        assertTrue(manifest.contains("@string/app_name"))
        assertTrue("the package must be the app's own", manifest.contains("package=\"host.vorv.app.notes\""))
        for (activity in listOf(
            "host.vorv.app.Main", "host.vorv.app.AddActivity", "host.vorv.app.DetailActivity",
            "host.vorv.app.Extra1Activity", "host.vorv.app.Extra2Activity",
        )) {
            assertTrue("the manifest does not declare $activity", manifest.contains(activity))
        }
    }

    @Test
    fun `values, a theme and a real icon are written`() {
        val strings = files.getValue("res/values/strings.xml")
        for (name in listOf("app_name", "home_title", "add_title", "detail_title", "extra_1_title", "save", "back")) {
            assertTrue("strings.xml has no $name", strings.contains("name=\"$name\""))
        }
        assertTrue(files.getValue("res/values/colors.xml").contains("name=\"primary\""))
        assertTrue(files.getValue("res/values/themes.xml").contains("parent=\"android:Theme.Material.Light.NoActionBar\""))
        assertTrue(files.getValue("res/values/dimens.xml").contains("<dimen"))
        assertTrue(files.getValue("res/mipmap-anydpi-v26/ic_launcher.xml").contains("<adaptive-icon"))
        assertTrue(files.getValue("res/drawable/ic_launcher_foreground.xml").contains("<vector"))
        for (density in listOf("mdpi", "hdpi", "xhdpi", "xxhdpi", "xxxhdpi")) {
            val name = "res/mipmap-$density/ic_launcher.png"
            assertTrue("no icon at $name", files.containsKey(name))
        }
    }

    @Test
    fun `the store is plain Kotlin that a test can run outside Android`() {
        val store = files.getValue("Store.kt")
        assertTrue("the store must not need Android", !store.contains("android."))
        assertTrue("the store takes the file it writes", store.contains("class Store(private val file: File)"))
        assertTrue(store.contains("fun add("))
        assertTrue(store.contains("fun delete("))
        assertTrue(store.contains("fun markOpened("))
    }

    @Test
    fun `every layout declares the ids its activity binds`() {
        for (screen in plan.screens) {
            val text = files.getValue(plan.layoutFor(screen))
            val ids = AppScaffold.requiredIds(plan, screen)
            assertTrue(
                "${plan.layoutFor(screen)} is missing its ids: ${LayoutCheck.missing(text, ids)}",
                LayoutCheck.missing(text, ids).isEmpty(),
            )
        }
    }
}
