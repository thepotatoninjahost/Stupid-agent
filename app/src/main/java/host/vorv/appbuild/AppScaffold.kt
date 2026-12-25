package host.vorv.appbuild

import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater

/**
 * The files app code writes, and the exact contract the model must satisfy.
 *
 * Everything here comes from the plan the model wrote for the owner's request:
 * one layout and one activity per screen, a manifest for all of them, strings,
 * colors, a theme, dimens, an adaptive icon with PNG fallbacks, and a store
 * whose entries hold exactly the plan's data fields. The launcher is the first
 * screen; every other screen gets its own form and its own activity class.
 *
 * The model's part is the screen content and, if it wants, the layouts. App
 * code never writes a file the model failed to write, and never invents a plan.
 */
object AppScaffold {

    data class ScaffoldFile(val name: String, val text: String = "", val bytes: ByteArray? = null)

    fun files(
        plan: AppPlan,
        identity: AppIdentity.Identity = AppIdentity.derive(plan.slug),
    ): List<ScaffoldFile> {
        if (plan.adaptive) return AdaptiveScaffold.files(plan, identity)
        val out = mutableListOf<ScaffoldFile>()
        out += ScaffoldFile("AndroidManifest.xml", manifest(plan, identity))
        out += ScaffoldFile("Main.kt", main(plan))
        for (screen in plan.screens.drop(1)) {
            out += ScaffoldFile(plan.activityFile(screen), screenActivity(plan, screen))
        }
        out += ScaffoldFile("Store.kt", store(plan.dataFields))
        out += ScaffoldFile("res/values/strings.xml", strings(plan, identity))
        out += ScaffoldFile("res/values/colors.xml", colors())
        out += ScaffoldFile("res/values/dimens.xml", dimens())
        out += ScaffoldFile("res/values/themes.xml", themes())
        for (screen in plan.screens) out += ScaffoldFile(plan.layoutFor(screen), layout(screen, plan))
        out += ScaffoldFile("res/drawable/ic_launcher_foreground.xml", foregroundIcon())
        out += ScaffoldFile("res/mipmap-anydpi-v26/ic_launcher.xml", adaptiveIcon())
        for ((folder, size) in ICON_SIZES) {
            out += ScaffoldFile("res/mipmap-$folder/ic_launcher.png", bytes = iconPng(size))
        }
        return out
    }

    /**
     * Order 11: the build files app code still writes for a model-owned app:
     * manifest, strings, colors, dimens, theme and icons. No Kotlin file and
     * no screen layout: Main.kt, the other classes and every layout are the
     * model's own work.
     */
    fun plumbingFiles(
        plan: AppPlan,
        identity: AppIdentity.Identity = AppIdentity.derive(plan.slug),
    ): List<ScaffoldFile> {
        val out = mutableListOf<ScaffoldFile>()
        out += ScaffoldFile("AndroidManifest.xml", manifest(plan, identity))
        out += ScaffoldFile("res/values/strings.xml", strings(plan, identity))
        out += ScaffoldFile("res/values/colors.xml", colors())
        out += ScaffoldFile("res/values/dimens.xml", dimens())
        out += ScaffoldFile("res/values/themes.xml", themes())
        out += ScaffoldFile("res/drawable/ic_launcher_foreground.xml", foregroundIcon())
        out += ScaffoldFile("res/mipmap-anydpi-v26/ic_launcher.xml", adaptiveIcon())
        for ((folder, size) in ICON_SIZES) {
            out += ScaffoldFile("res/mipmap-$folder/ic_launcher.png", bytes = iconPng(size))
        }
        return out
    }

    /** The Kotlin files app code writes; the rest belong to the model. */
    fun kotlinFiles(plan: AppPlan): Set<String> = AppPlan.scaffoldFiles(plan.screens)

    /**
     * The ids each generated layout must declare for its activity to bind it.
     * A model layout is checked against this before the build, so a renamed id
     * is a loud build error instead of a blank screen on the owner's phone.
     */
    fun requiredIds(plan: AppPlan, screen: AppScreen): List<String> =
        if (plan.adaptive) {
            AdaptiveScaffold.requiredIds(plan, screen)
        } else if (screen.id == plan.screens.first().id) {
            listOf("title", "list", "nav")
        } else {
            listOf("title", "list", "nav") +
                plan.dataFields.map { "input_$it" } +
                listOf("save", "back")
        }

    /**
     * The brief for `Screens.kt`, in the model's request. It names the method,
     * the labels and the views the screen test looks for, so a reply that
     * invents its own shape fails at the build instead of at the owner's phone.
     */
    fun spec(plan: AppPlan): String {
        if (plan.adaptive) return AdaptiveScaffold.spec(plan)
        return buildString {
        appendLine("Write ONE Kotlin file named ${AppPlan.REQUIRED_FILE} in package host.vorv.app.")
        appendLine()
        appendLine("It must declare exactly this object, with this signature:")
        appendLine()
        appendLine("package host.vorv.app")
        appendLine()
        appendLine("import android.app.Activity")
        appendLine("import android.widget.LinearLayout")
        appendLine()
        appendLine("object Screens {")
        appendLine("    fun show(activity: Activity, screen: String, list: LinearLayout, entries: List<Entry>, onOpen: (String) -> Unit)")
        appendLine("}")
        appendLine()
        appendLine("Rules:")
        appendLine("- Use real android.view widgets only: android.widget.TextView, android.widget.Button.")
        appendLine("  Create them with `Button(activity)`, set `.text = \"...\"`, and `list.addView(view)`.")
        appendLine("  Never draw text on a Canvas.")
        appendLine("- show: fill `list` for whichever screen id `screen` names. If `entries` is empty, add a")
        appendLine("  TextView with text \"Nothing saved yet\". For each entry add its own Button whose text")
        appendLine("  shows the entry's fields (${plan.dataFields.joinToString(", ")}); tapping it calls onOpen(entry.id).")
        appendLine("- The data class Entry is already written for you: " +
            "Entry(id: String, ${plan.dataFields.joinToString(", ") { "$it: String" }}).")
        appendLine("- Screen ids and titles: " +
            plan.screens.joinToString(", ") { "${it.id} = \"${it.title}\"" } + ".")
        appendLine("- The activities are already written and call " +
            "`Screens.show(this, \"<screen id>\", list, store.all()) { id -> ... }`. Only fill `list`.")
        appendLine("- No other imports besides android.app.Activity, android.widget.* and android.view.View if needed.")
        append("- Put the Kotlin file content right after the === FILE: Screens.kt === line. No markdown fence, no explanation.")
        }
    }

    // ---- the app code ---------------------------------------------------------

    private fun main(plan: AppPlan): String = buildString {
        val launcher = plan.screens.first()
        val others = plan.screens.drop(1)
        appendLine("package host.vorv.app")
        appendLine()
        appendLine("import android.app.Activity")
        appendLine("import android.content.Intent")
        appendLine("import android.os.Bundle")
        appendLine("import android.widget.Button")
        appendLine("import android.widget.LinearLayout")
        appendLine("import android.widget.TextView")
        appendLine("import java.io.File")
        appendLine()
        appendLine("/**")
        appendLine(" * The launcher for ${plan.name} (screen \"${launcher.id}\"). Written by app code, not by the model.")
        appendLine(" * It inflates the launcher layout, opens every other screen, and reloads the list")
        appendLine(" * whenever it returns to the front.")
        appendLine(" */")
        appendLine("class Main : Activity() {")
        appendLine("    private lateinit var store: Store")
        appendLine()
        appendLine("    override fun onCreate(savedInstanceState: Bundle?) {")
        appendLine("        super.onCreate(savedInstanceState)")
        appendLine("        store = Store(File(filesDir, \"data.txt\"))")
        appendLine("        setContentView(R.layout.activity_${launcher.id})")
        appendLine("        findViewById<TextView>(R.id.title).text = getString(R.string.${launcher.id}_title)")
        appendLine("        store.markOpened(\"${launcher.id}\", \"\")")
        appendLine("        val nav = findViewById<LinearLayout>(R.id.nav)")
        appendLine("        nav.removeAllViews()")
        if (others.isEmpty()) {
            appendLine("        val screens = listOf<Pair<String, Class<*>>>()")
        } else {
            appendLine("        val screens = listOf<Pair<String, Class<*>>>(")
            for (screen in others) {
                appendLine("            getString(R.string.${screen.id}_title) to ${plan.activityClass(screen)}::class.java,")
            }
            appendLine("        )")
        }
        appendLine("        for ((label, screen) in screens) {")
        appendLine("            val button = Button(this)")
        appendLine("            button.text = label")
        appendLine("            button.setOnClickListener { startActivity(Intent(this, screen)) }")
        appendLine("            nav.addView(button)")
        appendLine("        }")
        appendLine("        showList()")
        appendLine("    }")
        appendLine()
        appendLine("    override fun onResume() {")
        appendLine("        super.onResume()")
        appendLine("        showList()")
        appendLine("    }")
        appendLine()
        appendLine("    private fun showList() {")
        appendLine("        val list = findViewById<LinearLayout>(R.id.list)")
        appendLine("        list.removeAllViews()")
        appendLine("        Screens.show(this, \"${launcher.id}\", list, store.all()) { id -> openEntry(id) }")
        appendLine("    }")
        appendLine()
        appendLine("    private fun openEntry(id: String) {")
        appendLine("        store.markOpened(\"${launcher.id}\", id)")
        appendLine("        showList()")
        appendLine("    }")
        appendLine("}")
    }

    private fun screenActivity(plan: AppPlan, screen: AppScreen): String = buildString {
        val cls = plan.activityClass(screen)
        val fields = plan.dataFields
        appendLine("package host.vorv.app")
        appendLine()
        appendLine("import android.app.Activity")
        appendLine("import android.os.Bundle")
        appendLine("import android.widget.Button")
        appendLine("import android.widget.EditText")
        appendLine("import android.widget.LinearLayout")
        appendLine("import android.widget.TextView")
        appendLine("import java.io.File")
        appendLine()
        appendLine("/** ${screen.title}: a real form in a real layout. App code, not the model. */")
        appendLine("class $cls : Activity() {")
        appendLine("    private lateinit var store: Store")
        appendLine()
        appendLine("    override fun onCreate(savedInstanceState: Bundle?) {")
        appendLine("        super.onCreate(savedInstanceState)")
        appendLine("        setContentView(R.layout.activity_${screen.id})")
        appendLine("        store = Store(File(filesDir, \"data.txt\"))")
        appendLine("        findViewById<TextView>(R.id.title).text = getString(R.string.${screen.id}_title)")
        for ((index, field) in fields.withIndex()) {
            appendLine("        val field$index = findViewById<EditText>(R.id.input_$field)")
        }
        appendLine("        store.markOpened(\"${screen.id}\", \"\")")
        appendLine("        findViewById<Button>(R.id.save).setOnClickListener {")
        val args = fields.indices.joinToString(", ") { "field$it.text.toString()" }
        appendLine("            store.add($args)")
        appendLine("            finish()")
        appendLine("        }")
        appendLine("        findViewById<Button>(R.id.back).setOnClickListener { finish() }")
        appendLine("        showList()")
        appendLine("    }")
        appendLine()
        appendLine("    override fun onResume() {")
        appendLine("        super.onResume()")
        appendLine("        showList()")
        appendLine("    }")
        appendLine()
        appendLine("    private fun showList() {")
        appendLine("        val list = findViewById<LinearLayout>(R.id.list)")
        appendLine("        list.removeAllViews()")
        appendLine("        Screens.show(this, \"${screen.id}\", list, store.all()) { id -> openEntry(id) }")
        appendLine("    }")
        appendLine()
        appendLine("    private fun openEntry(id: String) {")
        appendLine("        store.markOpened(\"${screen.id}\", id)")
        appendLine("        showList()")
        appendLine("    }")
        appendLine("}")
    }

    /**
     * The app's own data, in one small file, reloaded on every read.
     *
     * Deliberately plain Kotlin with no Android imports, so a test can compile
     * this exact file, run it in two separate processes, and read the state back
     * after the first one exits.
     */
    internal fun store(fields: List<String>): String = buildString {
        val entryArgs = (listOf("id") + fields).joinToString(", ") { "val $it: String" }
        val entryValues = fields.joinToString(", ") { "unescape(parts[${2 + fields.indexOf(it)}])" }
        val addParams = fields.joinToString(", ") { "$it: String" }
        val addArgs = fields.joinToString(", ") { it }
        val writeParts = fields.joinToString(" + \"\\t\" + ") { "escape(entry.$it)" }
        appendLine("package host.vorv.app")
        appendLine()
        appendLine("import java.io.File")
        appendLine("import java.util.UUID")
        appendLine()
        appendLine("/** One saved entry. Written by app code, not by the model. */")
        appendLine("data class Entry($entryArgs)")
        appendLine()
        appendLine("/**")
        appendLine(" * The app's own data: entries and the last opened screen, in one text file.")
        appendLine(" * Every read goes to disk, so the state survives the process dying.")
        appendLine(" */")
        appendLine("class Store(private val file: File) {")
        appendLine()
        appendLine("    fun all(): List<Entry> = load().entries")
        appendLine()
        appendLine("    fun get(id: String): Entry? = all().firstOrNull { it.id == id }")
        appendLine()
        appendLine("    fun add($addParams): Entry {")
        appendLine("        val entry = Entry(UUID.randomUUID().toString(), $addArgs)")
        appendLine("        val data = load()")
        appendLine("        write(data.entries + entry, data.lastOpened)")
        appendLine("        return entry")
        appendLine("    }")
        appendLine()
        appendLine("    fun update(id: String, $addParams): Boolean {")
        appendLine("        val data = load()")
        appendLine("        if (data.entries.none { it.id == id }) return false")
        appendLine("        val entry = Entry(id, $addArgs)")
        appendLine("        write(data.entries.map { if (it.id == id) entry else it }, data.lastOpened)")
        appendLine("        return true")
        appendLine("    }")
        appendLine()
        appendLine("    fun delete(id: String) {")
        appendLine("        val data = load()")
        appendLine("        write(data.entries.filterNot { it.id == id }, data.lastOpened)")
        appendLine("    }")
        appendLine()
        appendLine("    fun markOpened(screen: String, value: String) {")
        appendLine("        val data = load()")
        appendLine("        write(data.entries, screen + \": \" + value)")
        appendLine("    }")
        appendLine()
        appendLine("    fun lastOpened(): String? = load().lastOpened")
        appendLine()
        appendLine("    private data class Data(val entries: List<Entry>, val lastOpened: String?)")
        appendLine()
        appendLine("    private fun load(): Data {")
        appendLine("        if (!file.isFile) return Data(emptyList(), null)")
        appendLine("        val entries = mutableListOf<Entry>()")
        appendLine("        var last: String? = null")
        appendLine("        for (line in try {")
        appendLine("            file.readLines()")
        appendLine("        } catch (e: Exception) {")
        appendLine("            return Data(emptyList(), null)")
        appendLine("        }) {")
        appendLine("            if (line.startsWith(\"ENTRY\\t\")) {")
        appendLine("                val parts = line.split('\\t')")
        appendLine("                if (parts.size >= ${2 + fields.size}) {")
        appendLine("                    entries += Entry(unescape(parts[1]), $entryValues)")
        appendLine("                }")
        appendLine("            } else if (line.startsWith(\"LAST\\t\")) {")
        appendLine("                last = unescape(line.removePrefix(\"LAST\\t\"))")
        appendLine("            }")
        appendLine("        }")
        appendLine("        return Data(entries, last)")
        appendLine("    }")
        appendLine()
        appendLine("    private fun write(entries: List<Entry>, lastOpened: String?) {")
        appendLine("        file.parentFile?.mkdirs()")
        appendLine("        val text = buildString {")
        appendLine("            for (entry in entries) {")
        appendLine("                appendLine(\"ENTRY\\t\" + escape(entry.id) + \"\\t\" + $writeParts)")
        appendLine("            }")
        appendLine("            if (lastOpened != null) appendLine(\"LAST\\t\" + escape(lastOpened))")
        appendLine("        }")
        appendLine("        val temp = File(file.parentFile, file.name + \".new\")")
        appendLine("        temp.writeText(text)")
        appendLine("        if (!temp.renameTo(file)) {")
        appendLine("            file.writeText(text)")
        appendLine("            temp.delete()")
        appendLine("        }")
        appendLine("    }")
        appendLine()
        appendLine("    private fun escape(value: String): String =")
        appendLine("        value.replace(\"\\\\\", \"\\\\\\\\\").replace(\"\\t\", \"\\\\t\").replace(\"\\n\", \"\\\\n\")")
        appendLine()
        appendLine("    private fun unescape(value: String): String {")
        appendLine("        val out = StringBuilder()")
        appendLine("        var i = 0")
        appendLine("        while (i < value.length) {")
        appendLine("            val c = value[i]")
        appendLine("            if (c == '\\\\' && i + 1 < value.length) {")
        appendLine("                when (value[i + 1]) {")
        appendLine("                    't' -> out.append('\\t')")
        appendLine("                    'n' -> out.append('\\n')")
        appendLine("                    else -> out.append(value[i + 1])")
        appendLine("                }")
        appendLine("                i += 2")
        appendLine("            } else {")
        appendLine("                out.append(c)")
        appendLine("                i++")
        appendLine("            }")
        appendLine("        }")
        appendLine("        return out.toString()")
        appendLine("    }")
        appendLine("}")
    }

    // ---- resources ------------------------------------------------------------

    internal fun manifest(plan: AppPlan, identity: AppIdentity.Identity): String = buildString {
        val launcher = plan.screens.first()
        appendLine("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
        appendLine("<manifest xmlns:android=\"http://schemas.android.com/apk/res/android\"")
        appendLine("    package=\"${identity.packageName}\"")
        appendLine("    android:versionCode=\"1\"")
        appendLine("    android:versionName=\"1.0\">")
        appendLine("    <uses-sdk android:minSdkVersion=\"24\" android:targetSdkVersion=\"34\"/>")
        appendLine("    <application")
        appendLine("        android:label=\"@string/app_name\"")
        appendLine("        android:icon=\"@mipmap/ic_launcher\"")
        appendLine("        android:theme=\"@style/AppTheme\"")
        appendLine("        android:allowBackup=\"true\"")
        appendLine("        android:supportsRtl=\"true\">")
        appendLine("        <activity android:name=\"host.vorv.app.${plan.activityClass(launcher)}\" android:exported=\"true\">")
        appendLine("            <intent-filter>")
        appendLine("                <action android:name=\"android.intent.action.MAIN\"/>")
        appendLine("                <category android:name=\"android.intent.category.LAUNCHER\"/>")
        appendLine("            </intent-filter>")
        appendLine("        </activity>")
        for (screen in plan.screens.drop(1)) {
            appendLine("        <activity android:name=\"host.vorv.app.${plan.activityClass(screen)}\" android:exported=\"false\"/>")
        }
        appendLine("    </application>")
        appendLine("</manifest>")
    }

    internal fun strings(plan: AppPlan, identity: AppIdentity.Identity): String = buildString {
        appendLine("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
        appendLine("<resources>")
        appendLine("    <string name=\"app_name\">${xml(identity.label)}</string>")
        for (screen in plan.screens) {
            appendLine("    <string name=\"${screen.id}_title\">${xml(screen.title)}</string>")
        }
        appendLine("    <string name=\"save\">Save</string>")
        appendLine("    <string name=\"back\">Back</string>")
        appendLine("    <string name=\"empty_list\">Nothing saved yet</string>")
        appendLine("</resources>")
    }

    internal fun colors(): String = """
        <?xml version="1.0" encoding="utf-8"?>
        <resources>
            <color name="primary">#FF102A43</color>
            <color name="accent">#FF4CC9F0</color>
            <color name="background">#FFFFFFFF</color>
            <color name="on_primary">#FFFFFFFF</color>
        </resources>
    """.trimIndent() + "\n"

    internal fun dimens(): String = """
        <?xml version="1.0" encoding="utf-8"?>
        <resources>
            <dimen name="screen_padding">20dp</dimen>
            <dimen name="title_size">26sp</dimen>
            <dimen name="body_size">16sp</dimen>
        </resources>
    """.trimIndent() + "\n"

    internal fun themes(): String = """
        <?xml version="1.0" encoding="utf-8"?>
        <resources>
            <style name="AppTheme" parent="android:Theme.Material.Light.NoActionBar">
                <item name="android:colorPrimary">@color/primary</item>
                <item name="android:colorAccent">@color/accent</item>
                <item name="android:windowBackground">@color/background</item>
                <item name="android:statusBarColor">@color/primary</item>
                <item name="android:windowLightStatusBar">false</item>
            </style>
        </resources>
    """.trimIndent() + "\n"

    /** One layout per screen, with the ids its activity binds. */
    private fun layout(screen: AppScreen, plan: AppPlan): String = buildString {
        appendLine("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
        appendLine("<LinearLayout xmlns:android=\"http://schemas.android.com/apk/res/android\"")
        appendLine("    android:orientation=\"vertical\"")
        appendLine("    android:layout_width=\"match_parent\"")
        appendLine("    android:layout_height=\"match_parent\"")
        appendLine("    android:padding=\"@dimen/screen_padding\"")
        appendLine("    android:background=\"@color/background\">")
        appendLine("    <TextView android:id=\"@+id/title\"")
        appendLine("        android:layout_width=\"wrap_content\"")
        appendLine("        android:layout_height=\"wrap_content\"")
        appendLine("        android:text=\"@string/${screen.id}_title\"")
        appendLine("        android:textSize=\"@dimen/title_size\"/>")
        if (screen.id != plan.screens.first().id) {
            for (field in plan.dataFields) {
                appendLine("    <EditText android:id=\"@+id/input_$field\"")
                appendLine("        android:layout_width=\"match_parent\"")
                appendLine("        android:layout_height=\"wrap_content\"")
                appendLine("        android:hint=\"${xml(field)}\"")
                appendLine("        android:contentDescription=\"${xml(field)}\"/>")
            }
            appendLine("    <Button android:id=\"@+id/save\"")
            appendLine("        android:layout_width=\"wrap_content\"")
            appendLine("        android:layout_height=\"wrap_content\"")
            appendLine("        android:text=\"@string/save\"/>")
            appendLine("    <Button android:id=\"@+id/back\"")
            appendLine("        android:layout_width=\"wrap_content\"")
            appendLine("        android:layout_height=\"wrap_content\"")
            appendLine("        android:text=\"@string/back\"/>")
        }
        appendLine("    <LinearLayout android:id=\"@+id/nav\"")
        appendLine("        android:layout_width=\"match_parent\"")
        appendLine("        android:layout_height=\"wrap_content\"")
        appendLine("        android:orientation=\"vertical\"/>")
        appendLine("    <LinearLayout android:id=\"@+id/list\"")
        appendLine("        android:layout_width=\"match_parent\"")
        appendLine("        android:layout_height=\"0dp\"")
        appendLine("        android:layout_weight=\"1\"")
        appendLine("        android:orientation=\"vertical\"/>")
        appendLine("</LinearLayout>")
    }

    internal fun foregroundIcon(): String = """
        <?xml version="1.0" encoding="utf-8"?>
        <vector xmlns:android="http://schemas.android.com/apk/res/android"
            android:width="108dp"
            android:height="108dp"
            android:viewportWidth="108"
            android:viewportHeight="108">
            <path
                android:pathData="M27,34 L54,80 L81,34 L68,34 L54,60 L40,34 Z"
                android:fillColor="#FF4CC9F0"/>
        </vector>
    """.trimIndent() + "\n"

    internal fun adaptiveIcon(): String = """
        <?xml version="1.0" encoding="utf-8"?>
        <adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
            <background android:drawable="@color/primary"/>
            <foreground android:drawable="@drawable/ic_launcher_foreground"/>
        </adaptive-icon>
    """.trimIndent() + "\n"

    internal fun xml(text: String): String = text
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")

    // ---- the PNG icons --------------------------------------------------------

    internal val ICON_SIZES = listOf(
        "mdpi" to 48, "hdpi" to 72, "xhdpi" to 96, "xxhdpi" to 144, "xxxhdpi" to 192,
    )

    /**
     * A real PNG for a launcher that does not read adaptive icons.
     *
     * Written here because the payload has no image library: RGB rows with the
     * theme's background, a lighter chevron in the middle, zlib for IDAT and a
     * CRC for each chunk. The bytes are checked by the APK checks and by
     * `aapt2`.
     */
    internal fun iconPng(size: Int): ByteArray {
        val background = 0x102A43
        val mark = 0x4CC9F0
        val raw = ByteArray(size * (size * 3 + 1))
        var at = 0
        for (y in 0 until size) {
            raw[at++] = 0 // filter: none
            for (x in 0 until size) {
                val px = if (inChevron(x, y, size)) mark else background
                raw[at++] = ((px shr 16) and 0xFF).toByte()
                raw[at++] = ((px shr 8) and 0xFF).toByte()
                raw[at++] = (px and 0xFF).toByte()
            }
        }
        val deflater = Deflater(9)
        deflater.setInput(raw)
        deflater.finish()
        val compressed = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        while (!deflater.finished()) {
            val n = deflater.deflate(buffer)
            compressed.write(buffer, 0, n)
        }
        deflater.end()

        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        val ihdr = ByteArray(13)
        put32(ihdr, 0, size)
        put32(ihdr, 4, size)
        ihdr[8] = 8 // bit depth
        ihdr[9] = 2 // truecolour
        pngChunk(out, "IHDR", ihdr)
        pngChunk(out, "IDAT", compressed.toByteArray())
        pngChunk(out, "IEND", ByteArray(0))
        return out.toByteArray()
    }

    /** A down chevron, in the same shape the vector foreground draws. */
    private fun inChevron(x: Int, y: Int, size: Int): Boolean {
        val cx = x.toFloat() / size
        val cy = y.toFloat() / size
        if (cy < 0.30f || cy > 0.72f) return false
        val left = 0.25f + (cy - 0.30f) * 0.55f
        val right = 0.75f - (cy - 0.30f) * 0.55f
        return cx >= left && cx <= left + 0.12f || cx <= right && cx >= right - 0.12f
    }

    private fun pngChunk(out: ByteArrayOutputStream, type: String, data: ByteArray) {
        val typeBytes = type.toByteArray(Charsets.US_ASCII)
        val length = ByteArray(4).also { put32(it, 0, data.size) }
        out.write(length)
        out.write(typeBytes)
        out.write(data)
        val crc = CRC32()
        crc.update(typeBytes)
        crc.update(data)
        val sum = ByteArray(4).also { put32(it, 0, crc.value.toInt()) }
        out.write(sum)
    }

    private fun put32(b: ByteArray, at: Int, value: Int) {
        b[at] = ((value ushr 24) and 0xFF).toByte()
        b[at + 1] = ((value ushr 16) and 0xFF).toByte()
        b[at + 2] = ((value ushr 8) and 0xFF).toByte()
        b[at + 3] = (value and 0xFF).toByte()
    }
}
