package host.vorv.appbuild

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The ceiling slice 2 removes: the scaffold now writes real resources, one
 * layout per screen, one activity per screen, a generated manifest, and an
 * adaptive icon — and its store can run on a plain JVM, which is what makes a
 * real process-death test possible.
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
        assertTrue(files.getValue("Main.kt").contains("findViewById<Button>(R.id.add)"))
        assertTrue(files.getValue("AddActivity.kt").contains("findViewById<EditText>(R.id.input_title)"))
        assertTrue(files.getValue("AddActivity.kt").contains("findViewById<Button>(R.id.save)"))
        assertTrue(files.getValue("DetailActivity.kt").contains("findViewById<Button>(R.id.delete)"))
        assertTrue(files.getValue("Extra1Activity.kt").contains("findViewById<TextView>(R.id.value)"))
    }

    @Test
    fun `navigation passes real values through intents`() {
        val main = files.getValue("Main.kt")
        assertTrue("the launcher must open an extra screen", main.contains("Extra1Activity::class.java"))
        assertTrue("the launcher must pass a value", main.contains("putExtra("))
        val extra = files.getValue("Extra1Activity.kt")
        assertTrue("the extra screen must read the value", extra.contains("getStringExtra("))
        assertTrue("the detail screen must read the note id", files.getValue("DetailActivity.kt").contains("getStringExtra("))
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
        for (name in listOf("app_name", "home_title", "add_title", "detail_title", "add", "save", "delete")) {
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
    fun `the store is plain Java that a test can run outside Android`() {
        val store = files.getValue("Store.kt")
        assertTrue("the store must not need Android", !store.contains("android."))
        assertTrue("the store takes the file it writes", store.contains("class Store(private val file: File)"))
        assertTrue(store.contains("fun add("))
        assertTrue(store.contains("fun delete("))
        assertTrue(store.contains("fun markOpened("))
    }

    @Test
    fun `the home layout declares every id its activity binds`() {
        for ((layout, ids) in listOf(
            "res/layout/activity_home.xml" to listOf("title", "list", "add", "nav"),
            "res/layout/activity_add.xml" to listOf("input_title", "input_body", "save"),
            "res/layout/activity_detail.xml" to listOf("title", "body", "delete"),
            "res/layout/activity_extra_1.xml" to listOf("title", "value", "back"),
        )) {
            val text = files.getValue(layout)
            assertTrue("$layout is missing its ids: ${LayoutCheck.missing(text, ids)}", LayoutCheck.missing(text, ids).isEmpty())
        }
    }
}
