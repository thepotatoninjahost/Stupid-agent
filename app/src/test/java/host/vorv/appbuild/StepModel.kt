package host.vorv.appbuild

/**
 * A stand-in model that answers one step at a time.
 *
 * Every file-writing prompt names its step ("Step: screen:home"), so this
 * helper can give the same answer a real model would give for that one step:
 * one file, with the ids the layout has to bind, and the generic `Screens.show`
 * object the scaffold calls. It is a stand-in, and every test that uses it says
 * so.
 */
internal object StepModel {

    private val STEP = Regex("""Step:\s+(\S+)""")

    fun stepId(prompt: String): String? = STEP.find(prompt)?.groupValues?.get(1)

    /** The reply for this step, or null when the step needs no file. */
    fun reply(prompt: String, plan: AppPlan, override: (String) -> String? = { null }): String? {
        val id = stepId(prompt) ?: return null
        override(id)?.let { return it }
        return when {
            id.startsWith("screen:") -> {
                val screen = plan.screens.firstOrNull { it.id == id.removePrefix("screen:") } ?: return null
                file(plan.layoutFor(screen), layout(plan, screen))
            }
            id == "content:${AppPlan.REQUIRED_FILE}" -> file(AppPlan.REQUIRED_FILE, screens)
            id.startsWith("file:") -> {
                val path = id.removePrefix("file:")
                feature(path)?.let { file(path, it) }
            }
            else -> null
        }
    }

    fun file(path: String, body: String): String =
        "=== FILE: $path ===\n" + body.trimEnd() + "\n"

    /** A real layout with exactly the ids the screen's activity binds. */
    fun layout(plan: AppPlan, screen: AppScreen): String {
        val ids = AppScaffold.requiredIds(plan, screen)
        return buildString {
            appendLine("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
            appendLine("<LinearLayout xmlns:android=\"http://schemas.android.com/apk/res/android\"")
            appendLine("    android:orientation=\"vertical\"")
            appendLine("    android:layout_width=\"match_parent\"")
            appendLine("    android:layout_height=\"match_parent\"")
            appendLine("    android:padding=\"@dimen/screen_padding\">")
            for (id in ids) {
                val tag = when {
                    id == "list" || id == "nav" -> "LinearLayout"
                    id.startsWith("input_") -> "EditText"
                    id == "save" || id == "back" -> "Button"
                    else -> "TextView"
                }
                appendLine("    <$tag android:id=\"@+id/$id\"")
                appendLine("        android:layout_width=\"match_parent\"")
                appendLine("        android:layout_height=\"wrap_content\"/>")
            }
            appendLine("</LinearLayout>")
        }
    }

    private fun feature(path: String): String? = when (path) {
        AppPlan.VALUES_FILE ->
            "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<resources><string name=\"model_note\">From the model</string></resources>"
        AppPlan.MANIFEST_EXTRA ->
            "<manifest xmlns:android=\"http://schemas.android.com/apk/res/android\">\n" +
                "    <application>\n" +
                "        <activity android:name=\".ExtraInfo\" android:exported=\"false\"/>\n" +
                "    </application>\n" +
                "</manifest>"
        "ExtraInfo.kt" -> """
            package host.vorv.app

            import android.app.Activity
            import android.os.Bundle
            import android.widget.TextView

            class ExtraInfo : Activity() {
                override fun onCreate(savedInstanceState: Bundle?) {
                    super.onCreate(savedInstanceState)
                    setContentView(TextView(this))
                }
            }
        """.trimIndent()
        else -> null
    }

    val screens: String = """
        package host.vorv.app

        import android.app.Activity
        import android.widget.Button
        import android.widget.LinearLayout
        import android.widget.TextView

        object Screens {
            fun show(activity: Activity, screen: String, list: LinearLayout, entries: List<Entry>, onOpen: (String) -> Unit) {
                if (entries.isEmpty()) {
                    val empty = TextView(activity)
                    empty.text = "Nothing saved yet"
                    list.addView(empty)
                }
                for (entry in entries) {
                    val row = Button(activity)
                    row.text = entry.title
                    row.setOnClickListener { onOpen(entry.id) }
                    list.addView(row)
                }
            }
        }
    """.trimIndent()
}
