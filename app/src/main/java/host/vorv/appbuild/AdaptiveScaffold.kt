package host.vorv.appbuild

/**
 * Order 9: the scaffold for a plan whose screens each name a role.
 *
 * The older scaffold made every non-launcher screen the same form over one
 * global record. That is enough for a notes app and not enough for a real
 * ledger: list screens must show only their own kind of record, an edit screen
 * must prefill and update an existing record, and report screens must add the
 * numbers up. This file writes those general pieces from the plan's roles. It
 * contains nothing about any one app: no money words, no fixed screens and no
 * fixed fields. The model still chooses every screen, field, file and the
 * screen content in Screens.kt.
 */
object AdaptiveScaffold {

    fun requiredIds(plan: AppPlan, screen: AppScreen): List<String> {
        if (screen.id == plan.screens.first().id) return listOf("title", "list", "nav")
        val base = listOf("title", "list", "nav")
        return if (screen.role == "add" || screen.role == "edit") {
            base + plan.dataFields.map { "input_$it" } + listOf("save", "back")
        } else {
            base + "back"
        }
    }

    fun files(plan: AppPlan, identity: AppIdentity.Identity): List<AppScaffold.ScaffoldFile> {
        val out = mutableListOf<AppScaffold.ScaffoldFile>()
        out += AppScaffold.ScaffoldFile("AndroidManifest.xml", AppScaffold.manifest(plan, identity))
        out += AppScaffold.ScaffoldFile("Main.kt", main(plan))
        for (screen in plan.screens.drop(1)) {
            out += AppScaffold.ScaffoldFile(plan.activityFile(screen), screenActivity(plan, screen))
        }
        out += AppScaffold.ScaffoldFile("Store.kt", AppScaffold.store(plan.dataFields))
        out += AppScaffold.ScaffoldFile("res/values/strings.xml", AppScaffold.strings(plan, identity))
        out += AppScaffold.ScaffoldFile("res/values/colors.xml", AppScaffold.colors())
        out += AppScaffold.ScaffoldFile("res/values/dimens.xml", AppScaffold.dimens())
        out += AppScaffold.ScaffoldFile("res/values/themes.xml", AppScaffold.themes())
        for (screen in plan.screens) {
            out += AppScaffold.ScaffoldFile(plan.layoutFor(screen), layout(screen, plan))
        }
        out += AppScaffold.ScaffoldFile("res/drawable/ic_launcher_foreground.xml", AppScaffold.foregroundIcon())
        out += AppScaffold.ScaffoldFile("res/mipmap-anydpi-v26/ic_launcher.xml", AppScaffold.adaptiveIcon())
        for ((folder, size) in AppScaffold.ICON_SIZES) {
            out += AppScaffold.ScaffoldFile("res/mipmap-$folder/ic_launcher.png", bytes = AppScaffold.iconPng(size))
        }
        return out
    }

    private fun role(screen: AppScreen): String = screen.role ?: "plain"

    private fun entriesExpr(plan: AppPlan, screen: AppScreen): String {
        val filter = screen.filter
        return if (screen.role == "list" && filter != null && "kind" in plan.dataFields) {
            "store.all().filter { it.kind == \"$filter\" }"
        } else {
            "store.all()"
        }
    }

    private fun main(plan: AppPlan): String = buildString {
        val launcher = plan.screens.first()
        val others = plan.screens.drop(1)
        val edit = plan.screens.firstOrNull { it.role == "edit" }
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
        appendLine("/** The launcher for ${plan.name} (screen \"${launcher.id}\"): ${role(launcher)}. App code. */")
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
        appendLine("        // The launcher adds every screen here; stack them so a long list")
        appendLine("        // of screens stays on screen and does not run off the right edge.")
        appendLine("        nav.orientation = LinearLayout.VERTICAL")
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
        appendLine("        Screens.show(this, \"${launcher.id}\", list, ${entriesExpr(plan, launcher)}) { id -> openEntry(id) }")
        appendLine("    }")
        appendLine()
        appendLine("    private fun openEntry(id: String) {")
        appendLine("        store.markOpened(\"${launcher.id}\", id)")
        if (edit != null && edit.id != launcher.id) {
            appendLine("        val intent = Intent(this, ${plan.activityClass(edit)}::class.java)")
            appendLine("        intent.putExtra(\"entry_id\", id)")
            appendLine("        startActivity(intent)")
        } else {
            appendLine("        showList()")
        }
        appendLine("    }")
        appendLine("}")
    }

    private fun screenActivity(plan: AppPlan, screen: AppScreen): String = buildString {
        val cls = plan.activityClass(screen)
        val fields = plan.dataFields
        val kind = role(screen)
        val form = kind == "add" || kind == "edit"
        val edit = plan.screens.firstOrNull { it.role == "edit" }
        appendLine("package host.vorv.app")
        appendLine()
        appendLine("import android.app.Activity")
        if (edit != null) appendLine("import android.content.Intent")
        appendLine("import android.os.Bundle")
        appendLine("import android.widget.Button")
        if (form) appendLine("import android.widget.EditText")
        appendLine("import android.widget.LinearLayout")
        appendLine("import android.widget.TextView")
        appendLine("import java.io.File")
        appendLine()
        appendLine("/** ${screen.title}: role $kind. App code, not the model. */")
        appendLine("class $cls : Activity() {")
        appendLine("    private lateinit var store: Store")
        if (kind == "edit") appendLine("    private var editingId: String? = null")
        appendLine()
        appendLine("    override fun onCreate(savedInstanceState: Bundle?) {")
        appendLine("        super.onCreate(savedInstanceState)")
        appendLine("        setContentView(R.layout.activity_${screen.id})")
        appendLine("        store = Store(File(filesDir, \"data.txt\"))")
        appendLine("        findViewById<TextView>(R.id.title).text = getString(R.string.${screen.id}_title)")
        appendLine("        store.markOpened(\"${screen.id}\", \"\")")
        if (form) {
            for ((index, field) in fields.withIndex()) {
                appendLine("        val field$index = findViewById<EditText>(R.id.input_$field)")
            }
            if (kind == "edit") {
                appendLine("        editingId = intent.getStringExtra(\"entry_id\")")
                appendLine("        val existing = editingId?.let { store.get(it) }")
                appendLine("        if (existing != null) {")
                for ((index, field) in fields.withIndex()) {
                    appendLine("            field$index.setText(existing.$field)")
                }
                appendLine("        }")
            }
            appendLine("        findViewById<Button>(R.id.save).setOnClickListener {")
            val args = fields.indices.joinToString(", ") { "field$it.text.toString()" }
            if (kind == "edit") {
                appendLine("            val id = editingId")
                appendLine("            if (id != null) {")
                appendLine("                store.update(id, $args)")
                appendLine("            } else {")
                appendLine("                store.add($args)")
                appendLine("            }")
            } else {
                appendLine("            store.add($args)")
            }
            appendLine("            finish()")
            appendLine("        }")
        }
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
        appendLine("        Screens.show(this, \"${screen.id}\", list, ${entriesExpr(plan, screen)}) { id -> openEntry(id) }")
        appendLine("    }")
        appendLine()
        appendLine("    private fun openEntry(id: String) {")
        appendLine("        store.markOpened(\"${screen.id}\", id)")
        if (edit != null) {
            appendLine("        val intent = Intent(this, ${plan.activityClass(edit)}::class.java)")
            appendLine("        intent.putExtra(\"entry_id\", id)")
            appendLine("        startActivity(intent)")
        } else {
            appendLine("        showList()")
        }
        appendLine("    }")
        appendLine("}")
    }

    private fun layout(screen: AppScreen, plan: AppPlan): String = buildString {
        val kind = role(screen)
        val form = kind == "add" || kind == "edit"
        val launcher = screen.id == plan.screens.first().id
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
        if (!launcher && form) {
            for (field in plan.dataFields) {
                appendLine("    <EditText android:id=\"@+id/input_$field\"")
                appendLine("        android:layout_width=\"match_parent\"")
                appendLine("        android:layout_height=\"wrap_content\"")
                appendLine("        android:hint=\"${AppScaffold.xml(field)}\"")
                appendLine("        android:contentDescription=\"${AppScaffold.xml(field)}\"/>")
            }
            appendLine("    <Button android:id=\"@+id/save\"")
            appendLine("        android:layout_width=\"wrap_content\"")
            appendLine("        android:layout_height=\"wrap_content\"")
            appendLine("        android:text=\"@string/save\"/>")
        }
        if (!launcher) {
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

    fun spec(plan: AppPlan): String {
        val fieldList = plan.dataFields.joinToString(", ") { "entry.$it" }
        return buildString {
            appendLine("Write ONE Kotlin file named ${AppPlan.REQUIRED_FILE} in package host.vorv.app.")
            appendLine()
            appendLine("It must declare exactly this object, with this signature:")
            appendLine("package host.vorv.app")
            appendLine("import android.app.Activity")
            appendLine("import android.widget.LinearLayout")
            appendLine("object Screens {")
            appendLine("    fun show(activity: Activity, screen: String, list: LinearLayout, entries: List<Entry>, onOpen: (String) -> Unit)")
            appendLine("}")
            appendLine()
            appendLine("Rules:")
            appendLine("- Use real android.view widgets only: android.widget.TextView, android.widget.Button.")
            appendLine("  Create them with `TextView(activity)` or `Button(activity)`, set `.text`, and `list.addView(view)`.")
            appendLine("- The data class Entry is already written for you: " +
                "Entry(id: String, ${plan.dataFields.joinToString(", ") { "$it: String" }}).")
            appendLine("- Entry has ONLY these fields: id, ${plan.dataFields.joinToString(", ")}. Never reference any other field.")
            appendLine("- `entries` on a list screen already holds only that screen's rows. On home and report it holds every saved entry.")
            appendLine("- The `screen` argument is always the screen id, not the title. Branch on these exact values:")
            for (screen in plan.screens) {
                appendLine("  \"${screen.id}\" = title \"${screen.title}\", role ${role(screen)}")
            }
            appendLine("- Screen roles (use the id in `when (screen)`):")
            for (screen in plan.screens) {
                when (val role = role(screen)) {
                    "home" -> appendLine(
                        "  id \"${screen.id}\" (${screen.title}): the launcher dashboard. Add TextViews for the summary below.",
                    )
                    "list" -> appendLine(
                        "  id \"${screen.id}\" (${screen.title}): shows saved entries" +
                            (screen.filter?.let { " whose kind is \"$it\"" } ?: "") +
                            ". Add one Button per entry whose text includes the entry's values ($fieldList); tapping it calls onOpen(entry.id).",
                    )
                    "add" -> appendLine("  id \"${screen.id}\" (${screen.title}): a form. App code wires the fields and Save, so add only a short TextView instruction and optionally the saved entries. Do not replace Save or Back.")
                    "edit" -> appendLine("  id \"${screen.id}\" (${screen.title}): the edit form. App code prefills the chosen entry and saves it. Add a short TextView instruction and list saved entries as Buttons that call onOpen(entry.id). Do not replace Save or Back.")
                    "report" -> appendLine("  id \"${screen.id}\" (${screen.title}): the summary screen. Add the summary below and list every saved entry with its fields.")
                    else -> appendLine("  id \"${screen.id}\" (${screen.title}): show useful text or the saved entries.")
                }
            }
            appendLine("- Summary: every home and report screen MUST add a TextView with text \"Total entries: \" + entries.size.")
            appendLine("  For example, 2 saved entries must show exactly: Total entries: 2.")
            appendLine("  Report screen: also compute a real summary for numeric fields when present using toDoubleOrNull() ?: 0.0 and label each plainly (for example \"Total reps: \" + sum), without naming fields that are not in Entry.")
            appendLine("- The list and edit screens show entries as Buttons using only the fields listed above.")
            appendLine("- When entries is empty, add a TextView with text \"Nothing saved yet\" before the totals.")
            appendLine("- For a list screen, show the entries passed in; do not hide them.")
            appendLine("- No other imports besides android.app.Activity, android.widget.*, android.view.View and java.util.Locale if needed.")
            appendLine("- Put the Kotlin file content right after the === FILE: ${AppPlan.REQUIRED_FILE} === line. No markdown fence, no explanation.")
        }
    }
}
