package host.vorv.appbuild

import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater

/**
 * The files app code writes, and the exact contract the model must satisfy.
 *
 * Slice 1 built one activity and drew every screen in code, so what it could
 * make was a sample. Slice 2 writes a real app: one layout per screen, one
 * activity per screen, a generated manifest for all of them, strings, colors,
 * a theme, dimens, an adaptive icon with PNG fallbacks, and a store that is
 * plain Java so a test can prove its state survives a process death.
 *
 * The model's part is the screen content and, if it wants, the layouts. A
 * layout it does not write is generated here and the card says so.
 */
object AppScaffold {

    data class ScaffoldFile(val name: String, val text: String = "", val bytes: ByteArray? = null)

    fun files(
        plan: AppPlan,
        identity: AppIdentity.Identity = AppIdentity.derive(plan.slug),
    ): List<ScaffoldFile> {
        val out = mutableListOf<ScaffoldFile>()
        out += ScaffoldFile("AndroidManifest.xml", manifest(plan, identity))
        out += ScaffoldFile("Main.kt", main(plan))
        out += ScaffoldFile("AddActivity.kt", addActivity(plan))
        out += ScaffoldFile("DetailActivity.kt", detailActivity(plan))
        for (screen in plan.extraScreens) {
            val (name, text) = extraActivity(plan, screen)
            out += ScaffoldFile(name, text)
        }
        out += ScaffoldFile("Store.kt", store())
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

    /** The Kotlin files app code writes; the rest belong to the model. */
    fun kotlinFiles(plan: AppPlan): Set<String> = AppPlan.scaffoldFiles(plan.screens)

    /**
     * What app code writes when the model's version of one file cannot be used.
     *
     * His rule: a failed step tries a different way instead of stopping. This is
     * that way, and the card says it happened; nothing here pretends the model
     * wrote it.
     */
    fun fallbackFile(plan: AppPlan, path: String): String? = when {
        plan.screens.any { plan.layoutFor(it) == path } -> {
            val screen = plan.screens.first { plan.layoutFor(it) == path }
            fallbackLayout(plan, screen)
        }
        path == AppPlan.REQUIRED_FILE -> fallbackScreens()
        path == AppPlan.VALUES_FILE -> "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<resources/>\n"
        path == AppPlan.MANIFEST_EXTRA -> "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n" +
            "<manifest xmlns:android=\"http://schemas.android.com/apk/res/android\"/>\n"
        path.endsWith(".kt") -> fallbackClass(path)
        else -> null
    }

    fun fallbackLayout(plan: AppPlan, screen: AppScreen): String = layout(screen, plan)

    /** A real `Screens` object with the exact signature the launcher calls. */
    fun fallbackScreens(): String = """
        package host.vorv.app

        import android.app.Activity
        import android.widget.Button
        import android.widget.LinearLayout
        import android.widget.TextView

        /** Written by app code after the model's file could not be used. */
        object Screens {
            fun home(activity: Activity, list: LinearLayout, notes: List<Note>, onAdd: () -> Unit, onOpen: (String) -> Unit) {
                if (notes.isEmpty()) {
                    val empty = TextView(activity)
                    empty.text = "No notes yet"
                    list.addView(empty)
                }
                for (note in notes) {
                    val row = Button(activity)
                    row.text = note.title
                    row.setOnClickListener { onOpen(note.id) }
                    list.addView(row)
                }
                val add = Button(activity)
                add.text = "Add"
                add.setOnClickListener { onAdd() }
                list.addView(add)
            }
        }
    """.trimIndent() + "\n"

    /** A real activity class, named after the file, for a class the model botched. */
    fun fallbackClass(path: String): String {
        val cls = path.substringAfterLast('/').removeSuffix(".kt")
        return """
            package host.vorv.app

            import android.app.Activity
            import android.os.Bundle
            import android.widget.TextView

            /** Written by app code after the model's file could not be used. */
            class $cls : Activity() {
                override fun onCreate(savedInstanceState: Bundle?) {
                    super.onCreate(savedInstanceState)
                    setContentView(TextView(this))
                }
            }
        """.trimIndent() + "\n"
    }

    /**
     * The ids each generated layout must declare for its activity to bind it.
     * A model layout is checked against this before the build, so a renamed id
     * is a loud build error instead of a blank screen on the owner's phone.
     */
    fun requiredIds(plan: AppPlan, screen: AppScreen): List<String> = when (screen.id) {
        "home" -> listOf("title", "list", "nav", "add")
        "add" -> listOf("title", "input_title", "input_body", "save")
        "detail" -> listOf("title", "body", "delete")
        else -> listOf("title", "value", "back")
    }

    /**
     * The brief for `Screens.kt`, in the model's request. It names every method,
     * every label and the views the screen test looks for, so a reply that
     * invents its own shape fails at the build instead of at the owner's phone.
     */
    fun spec(plan: AppPlan): String = """
        Write ONE Kotlin file named ${AppPlan.REQUIRED_FILE} in package host.vorv.app.

        It must declare exactly this object, with this signature:

        package host.vorv.app

        import android.app.Activity
        import android.widget.LinearLayout

        object Screens {
            fun home(activity: Activity, list: LinearLayout, notes: List<Note>, onAdd: () -> Unit, onOpen: (String) -> Unit)
        }

        Rules:
        - Use real android.view widgets only: android.widget.TextView, android.widget.Button.
          Create them with `Button(activity)`, set `.text = "..."`, and `list.addView(view)`.
          Never draw text on a Canvas.
        - home: add a Button with text exactly "Add" that calls onAdd(). Show every note title as
          its own Button (text = note.title); tapping it calls onOpen(note.id). If the list is empty,
          add a TextView with text "No notes yet".
        - The data class Note is already written for you: Note(id: String, title: String, body: String).
        - The layout already holds the title, the Add button and the navigation; only fill `list`.
        - No other imports besides android.app.Activity, android.widget.* and android.view.View if needed.
        - Return the file content only. No markdown fence, no explanation.

        The screen titles app code prints are:
        home = "${plan.homeTitle}", add = "${plan.addTitle}", detail = "${plan.detailTitle}".
    """.trimIndent()

    // ---- the app code ---------------------------------------------------------

    private fun main(plan: AppPlan): String = buildString {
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
        appendLine(" * The launcher for ${plan.name}. Written by app code, not by the model.")
        appendLine(" * It inflates a real layout, opens every extra screen by intent, and")
        appendLine(" * reloads the list whenever it returns to the front.")
        appendLine(" */")
        appendLine("class Main : Activity() {")
        appendLine("    private lateinit var store: Store")
        appendLine()
        appendLine("    override fun onCreate(savedInstanceState: Bundle?) {")
        appendLine("        super.onCreate(savedInstanceState)")
        appendLine("        store = Store(File(filesDir, \"notes.txt\"))")
        appendLine("        setContentView(R.layout.activity_home)")
        appendLine("        findViewById<TextView>(R.id.title).text = getString(R.string.home_title)")
        appendLine("        findViewById<Button>(R.id.add).setOnClickListener { openAdd() }")
        appendLine("        store.markOpened(\"home\", \"\")")
        appendLine("        val nav = findViewById<LinearLayout>(R.id.nav)")
        appendLine("        nav.removeAllViews()")
        appendLine("        val extras = listOf<Pair<String, Class<*>>>(")
        for (screen in plan.extraScreens) {
            appendLine("            getString(R.string.${screen.id}_title) to ${activityClass(screen)}::class.java,")
        }
        appendLine("        )")
        appendLine("        for ((label, screen) in extras) {")
        appendLine("            val button = Button(this)")
        appendLine("            button.text = label")
        appendLine("            button.setOnClickListener { openExtra(screen, label) }")
        appendLine("            nav.addView(button)")
        appendLine("        }")
        appendLine("        showNotes()")
        appendLine("    }")
        appendLine()
        appendLine("    override fun onResume() {")
        appendLine("        super.onResume()")
        appendLine("        showNotes()")
        appendLine("    }")
        appendLine()
        appendLine("    private fun openAdd() {")
        appendLine("        startActivity(Intent(this, AddActivity::class.java))")
        appendLine("    }")
        appendLine()
        appendLine("    private fun openExtra(screen: Class<*>, label: String) {")
        appendLine("        startActivity(")
        appendLine("            Intent(this, screen)")
        appendLine("                .putExtra(\"screen\", label)")
        appendLine("                .putExtra(\"value\", \"opened from \" + getString(R.string.app_name)),")
        appendLine("        )")
        appendLine("    }")
        appendLine()
        appendLine("    private fun showNotes() {")
        appendLine("        val list = findViewById<LinearLayout>(R.id.list)")
        appendLine("        list.removeAllViews()")
        appendLine("        Screens.home(this, list, store.all(), { openAdd() }) { id ->")
        appendLine("            startActivity(Intent(this, DetailActivity::class.java).putExtra(\"note_id\", id))")
        appendLine("        }")
        appendLine("    }")
        appendLine("}")
    }

    private fun addActivity(plan: AppPlan): String = buildString {
        appendLine("package host.vorv.app")
        appendLine()
        appendLine("import android.app.Activity")
        appendLine("import android.os.Bundle")
        appendLine("import android.widget.Button")
        appendLine("import android.widget.EditText")
        appendLine("import android.widget.TextView")
        appendLine("import java.io.File")
        appendLine()
        appendLine("/** ${plan.addTitle}: a real form in a real layout. App code, not the model. */")
        appendLine("class AddActivity : Activity() {")
        appendLine("    override fun onCreate(savedInstanceState: Bundle?) {")
        appendLine("        super.onCreate(savedInstanceState)")
        appendLine("        setContentView(R.layout.activity_add)")
        appendLine("        val store = Store(File(filesDir, \"notes.txt\"))")
        appendLine("        findViewById<TextView>(R.id.title).text = getString(R.string.add_title)")
        appendLine("        val title = findViewById<EditText>(R.id.input_title)")
        appendLine("        val body = findViewById<EditText>(R.id.input_body)")
        appendLine("        if (savedInstanceState != null) {")
        appendLine("            title.setText(savedInstanceState.getString(\"title_text\", \"\"))")
        appendLine("            body.setText(savedInstanceState.getString(\"body_text\", \"\"))")
        appendLine("        }")
        appendLine("        findViewById<Button>(R.id.save).setOnClickListener {")
        appendLine("            val name = title.text.toString().trim()")
        appendLine("            if (name.isNotEmpty()) {")
        appendLine("                store.add(name, body.text.toString())")
        appendLine("                finish()")
        appendLine("            }")
        appendLine("        }")
        appendLine("    }")
        appendLine()
        appendLine("    override fun onSaveInstanceState(outState: Bundle) {")
        appendLine("        super.onSaveInstanceState(outState)")
        appendLine("        outState.putString(\"title_text\", findViewById<EditText>(R.id.input_title).text.toString())")
        appendLine("        outState.putString(\"body_text\", findViewById<EditText>(R.id.input_body).text.toString())")
        appendLine("    }")
        appendLine("}")
    }

    private fun detailActivity(plan: AppPlan): String = buildString {
        appendLine("package host.vorv.app")
        appendLine()
        appendLine("import android.app.Activity")
        appendLine("import android.os.Bundle")
        appendLine("import android.widget.Button")
        appendLine("import android.widget.TextView")
        appendLine("import java.io.File")
        appendLine()
        appendLine("/** ${plan.detailTitle}: opened by note id, which arrived in the intent. */")
        appendLine("class DetailActivity : Activity() {")
        appendLine("    override fun onCreate(savedInstanceState: Bundle?) {")
        appendLine("        super.onCreate(savedInstanceState)")
        appendLine("        setContentView(R.layout.activity_detail)")
        appendLine("        val store = Store(File(filesDir, \"notes.txt\"))")
        appendLine("        val noteId = intent.getStringExtra(\"note_id\").orEmpty()")
        appendLine("        val note = store.get(noteId)")
        appendLine("        if (note == null) {")
        appendLine("            finish()")
        appendLine("            return")
        appendLine("        }")
        appendLine("        findViewById<TextView>(R.id.title).text = note.title")
        appendLine("        findViewById<TextView>(R.id.body).text = note.body")
        appendLine("        store.markOpened(\"detail\", note.title)")
        appendLine("        findViewById<Button>(R.id.delete).setOnClickListener {")
        appendLine("            store.delete(note.id)")
        appendLine("            finish()")
        appendLine("        }")
        appendLine("    }")
        appendLine("}")
    }

    /** The class name and file name for one extra screen. */
    private fun activityClass(screen: AppScreen): String =
        screen.id.split('_').joinToString("") { part -> part.replaceFirstChar { it.uppercase() } } + "Activity"

    private fun extraActivity(plan: AppPlan, screen: AppScreen): Pair<String, String> {
        val cls = activityClass(screen)
        val text = buildString {
            appendLine("package host.vorv.app")
            appendLine()
            appendLine("import android.app.Activity")
            appendLine("import android.os.Bundle")
            appendLine("import android.widget.Button")
            appendLine("import android.widget.TextView")
            appendLine("import java.io.File")
            appendLine()
            appendLine("/** ${screen.title}: its own activity, its own layout, a value from the launcher. */")
            appendLine("class $cls : Activity() {")
            appendLine("    override fun onCreate(savedInstanceState: Bundle?) {")
            appendLine("        super.onCreate(savedInstanceState)")
            appendLine("        setContentView(R.layout.activity_${screen.id})")
            appendLine("        val screen = intent.getStringExtra(\"screen\") ?: getString(R.string.${screen.id}_title)")
            appendLine("        val value = intent.getStringExtra(\"value\").orEmpty()")
            appendLine("        findViewById<TextView>(R.id.title).text = screen")
            appendLine("        findViewById<TextView>(R.id.value).text = value")
            appendLine("        Store(File(filesDir, \"notes.txt\")).markOpened(screen, value)")
            appendLine("        findViewById<Button>(R.id.back).setOnClickListener { finish() }")
            appendLine("    }")
            appendLine("}")
        }
        return "$cls.kt" to text
    }

    /**
     * The app's own data, in one small file, reloaded on every read.
     *
     * Deliberately plain Java: no Context and no org.json, so a test can compile
     * this exact file, run it in two separate processes, and read the state back
     * after the first one exits.
     */
    private fun store(): String = """
        package host.vorv.app

        import java.io.File
        import java.util.UUID

        /** One note. Written by app code, not by the model. */
        data class Note(val id: String, val title: String, val body: String)

        /**
         * The app's own data: notes and the last opened screen, in one text file.
         * Every read goes to disk, so the state survives the process dying.
         */
        class Store(private val file: File) {

            fun all(): List<Note> = load().notes

            fun get(id: String): Note? = all().firstOrNull { it.id == id }

            fun add(title: String, body: String): Note {
                val note = Note(UUID.randomUUID().toString(), title, body)
                val data = load()
                write(data.notes + note, data.lastOpened)
                return note
            }

            fun delete(id: String) {
                val data = load()
                write(data.notes.filterNot { it.id == id }, data.lastOpened)
            }

            fun markOpened(screen: String, value: String) {
                val data = load()
                write(data.notes, screen + ": " + value)
            }

            fun lastOpened(): String? = load().lastOpened

            private data class Data(val notes: List<Note>, val lastOpened: String?)

            private fun load(): Data {
                if (!file.isFile) return Data(emptyList(), null)
                val notes = mutableListOf<Note>()
                var last: String? = null
                for (line in try {
                    file.readLines()
                } catch (e: Exception) {
                    return Data(emptyList(), null)
                }) {
                    if (line.startsWith("NOTE\t")) {
                        val parts = line.split('\t')
                        if (parts.size >= 4) notes += Note(unescape(parts[1]), unescape(parts[2]), unescape(parts[3]))
                    } else if (line.startsWith("LAST\t")) {
                        last = unescape(line.removePrefix("LAST\t"))
                    }
                }
                return Data(notes, last)
            }

            private fun write(notes: List<Note>, lastOpened: String?) {
                file.parentFile?.mkdirs()
                val text = buildString {
                    for (note in notes) {
                        appendLine("NOTE\t" + escape(note.id) + "\t" + escape(note.title) + "\t" + escape(note.body))
                    }
                    if (lastOpened != null) appendLine("LAST\t" + escape(lastOpened))
                }
                val temp = File(file.parentFile, file.name + ".new")
                temp.writeText(text)
                if (!temp.renameTo(file)) {
                    file.writeText(text)
                    temp.delete()
                }
            }

            private fun escape(value: String): String =
                value.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n")

            private fun unescape(value: String): String {
                val out = StringBuilder()
                var i = 0
                while (i < value.length) {
                    val c = value[i]
                    if (c == '\\' && i + 1 < value.length) {
                        when (value[i + 1]) {
                            't' -> out.append('\t')
                            'n' -> out.append('\n')
                            else -> out.append(value[i + 1])
                        }
                        i += 2
                    } else {
                        out.append(c)
                        i++
                    }
                }
                return out.toString()
            }
        }
    """.trimIndent() + "\n"

    // ---- resources ------------------------------------------------------------

    private fun manifest(plan: AppPlan, identity: AppIdentity.Identity): String = buildString {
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
        appendLine("        <activity android:name=\"host.vorv.app.Main\" android:exported=\"true\">")
        appendLine("            <intent-filter>")
        appendLine("                <action android:name=\"android.intent.action.MAIN\"/>")
        appendLine("                <category android:name=\"android.intent.category.LAUNCHER\"/>")
        appendLine("            </intent-filter>")
        appendLine("        </activity>")
        appendLine("        <activity android:name=\"host.vorv.app.AddActivity\" android:exported=\"false\"/>")
        appendLine("        <activity android:name=\"host.vorv.app.DetailActivity\" android:exported=\"false\"/>")
        for (screen in plan.extraScreens) {
            appendLine("        <activity android:name=\"host.vorv.app.${activityClass(screen)}\" android:exported=\"false\"/>")
        }
        appendLine("    </application>")
        appendLine("</manifest>")
    }

    private fun strings(plan: AppPlan, identity: AppIdentity.Identity): String = buildString {
        appendLine("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
        appendLine("<resources>")
        appendLine("    <string name=\"app_name\">${xml(identity.label)}</string>")
        appendLine("    <string name=\"home_title\">${xml(plan.homeTitle)}</string>")
        appendLine("    <string name=\"add_title\">${xml(plan.addTitle)}</string>")
        appendLine("    <string name=\"detail_title\">${xml(plan.detailTitle)}</string>")
        for (screen in plan.extraScreens) appendLine("    <string name=\"${screen.id}_title\">${xml(screen.title)}</string>")
        appendLine("    <string name=\"add\">Add</string>")
        appendLine("    <string name=\"save\">Save</string>")
        appendLine("    <string name=\"delete\">Delete</string>")
        appendLine("    <string name=\"back\">Back</string>")
        appendLine("    <string name=\"empty_list\">No notes yet</string>")
        appendLine("</resources>")
    }

    private fun colors(): String = """
        <?xml version="1.0" encoding="utf-8"?>
        <resources>
            <color name="primary">#FF102A43</color>
            <color name="accent">#FF4CC9F0</color>
            <color name="background">#FFFFFFFF</color>
            <color name="on_primary">#FFFFFFFF</color>
        </resources>
    """.trimIndent() + "\n"

    private fun dimens(): String = """
        <?xml version="1.0" encoding="utf-8"?>
        <resources>
            <dimen name="screen_padding">20dp</dimen>
            <dimen name="title_size">26sp</dimen>
            <dimen name="body_size">16sp</dimen>
        </resources>
    """.trimIndent() + "\n"

    private fun themes(): String = """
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
    private fun layout(screen: AppScreen, plan: AppPlan): String = when (screen.id) {
        "home" -> """
            <?xml version="1.0" encoding="utf-8"?>
            <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
                android:orientation="vertical"
                android:layout_width="match_parent"
                android:layout_height="match_parent"
                android:padding="@dimen/screen_padding"
                android:background="@color/background">
                <TextView android:id="@+id/title"
                    android:layout_width="wrap_content"
                    android:layout_height="wrap_content"
                    android:text="@string/home_title"
                    android:textSize="@dimen/title_size"/>
                <Button android:id="@+id/add"
                    android:layout_width="wrap_content"
                    android:layout_height="wrap_content"
                    android:text="@string/add"/>
                <LinearLayout android:id="@+id/list"
                    android:layout_width="match_parent"
                    android:layout_height="0dp"
                    android:layout_weight="1"
                    android:orientation="vertical"/>
                <LinearLayout android:id="@+id/nav"
                    android:layout_width="match_parent"
                    android:layout_height="wrap_content"
                    android:orientation="vertical"/>
            </LinearLayout>
        """.trimIndent() + "\n"
        "add" -> """
            <?xml version="1.0" encoding="utf-8"?>
            <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
                android:orientation="vertical"
                android:layout_width="match_parent"
                android:layout_height="match_parent"
                android:padding="@dimen/screen_padding"
                android:background="@color/background">
                <TextView android:id="@+id/title"
                    android:layout_width="wrap_content"
                    android:layout_height="wrap_content"
                    android:text="@string/add_title"
                    android:textSize="@dimen/title_size"/>
                <EditText android:id="@+id/input_title"
                    android:layout_width="match_parent"
                    android:layout_height="wrap_content"
                    android:hint="@string/home_title"/>
                <EditText android:id="@+id/input_body"
                    android:layout_width="match_parent"
                    android:layout_height="wrap_content"
                    android:inputType="textMultiLine"
                    android:hint="@string/detail_title"/>
                <Button android:id="@+id/save"
                    android:layout_width="wrap_content"
                    android:layout_height="wrap_content"
                    android:text="@string/save"/>
            </LinearLayout>
        """.trimIndent() + "\n"
        "detail" -> """
            <?xml version="1.0" encoding="utf-8"?>
            <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
                android:orientation="vertical"
                android:layout_width="match_parent"
                android:layout_height="match_parent"
                android:padding="@dimen/screen_padding"
                android:background="@color/background">
                <TextView android:id="@+id/title"
                    android:layout_width="wrap_content"
                    android:layout_height="wrap_content"
                    android:text="@string/detail_title"
                    android:textSize="@dimen/title_size"/>
                <TextView android:id="@+id/body"
                    android:layout_width="match_parent"
                    android:layout_height="wrap_content"
                    android:textSize="@dimen/body_size"/>
                <Button android:id="@+id/delete"
                    android:layout_width="wrap_content"
                    android:layout_height="wrap_content"
                    android:text="@string/delete"/>
            </LinearLayout>
        """.trimIndent() + "\n"
        else -> """
            <?xml version="1.0" encoding="utf-8"?>
            <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
                android:orientation="vertical"
                android:layout_width="match_parent"
                android:layout_height="match_parent"
                android:padding="@dimen/screen_padding"
                android:background="@color/background">
                <TextView android:id="@+id/title"
                    android:layout_width="wrap_content"
                    android:layout_height="wrap_content"
                    android:text="@string/${screen.id}_title"
                    android:textSize="@dimen/title_size"/>
                <TextView android:id="@+id/value"
                    android:layout_width="match_parent"
                    android:layout_height="wrap_content"
                    android:textSize="@dimen/body_size"/>
                <Button android:id="@+id/back"
                    android:layout_width="wrap_content"
                    android:layout_height="wrap_content"
                    android:text="@string/back"/>
            </LinearLayout>
        """.trimIndent() + "\n"
    }

    private fun foregroundIcon(): String = """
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

    private fun adaptiveIcon(): String = """
        <?xml version="1.0" encoding="utf-8"?>
        <adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
            <background android:drawable="@color/primary"/>
            <foreground android:drawable="@drawable/ic_launcher_foreground"/>
        </adaptive-icon>
    """.trimIndent() + "\n"

    private fun xml(text: String): String = text
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")

    // ---- the PNG icons --------------------------------------------------------

    private val ICON_SIZES = listOf(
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
    private fun iconPng(size: Int): ByteArray {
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
