package host.vorv.appbuild

import java.io.ByteArrayInputStream
import javax.xml.parsers.DocumentBuilderFactory

/**
 * What a layout must declare for its activity to bind it.
 *
 * The scaffold gets its views by id from the layout (`findViewById`). A model
 * layout that is well-formed but names its list `itemList` would compile and
 * then crash the moment the screen opens. This check runs before the build and
 * names the missing id, so the failure is a loud build error, not a blank app.
 */
object LayoutCheck {

    private val ID = Regex("""@\+id/([A-Za-z_][A-Za-z0-9_]*)""")

    /** The ids a layout declares with `@+id/name`. */
    fun ids(xml: String): Set<String> = ID.findAll(xml).map { it.groupValues[1] }.toSet()

    /** Required ids the layout does not declare, in the order asked for. */
    fun missing(xml: String, required: List<String>): List<String> {
        val declared = ids(xml)
        return required.filterNot { it in declared }
    }

    /** The first missing id, or null when the layout binds everything. */
    fun firstMissing(layout: String, required: List<String>): String? = missing(layout, required).firstOrNull()

    /** Views the scaffold app can inflate: plain Android widgets, no libraries. */
    val ALLOWED_VIEWS = setOf(
        "LinearLayout", "FrameLayout", "ScrollView", "HorizontalScrollView", "TableLayout",
        "TableRow", "TextView", "EditText", "Button", "ImageView", "View", "Space",
        "CheckBox", "RadioButton", "ToggleButton", "Switch", "ProgressBar", "SeekBar",
        "RatingBar",
    )

    private val TAG = Regex("""<\s*([A-Za-z][A-Za-z0-9_.:-]*)""")
    private val ATTR = Regex("""\s([A-Za-z_][A-Za-z0-9_.:-]*)\s*=\s*["']""")
    private val APP_ATTR = Regex("""\bapp:[A-Za-z0-9_]+=""")
    private val RES_REF = Regex("""@(?:\+)?(string|color|dimen|style|drawable|layout|menu|mipmap|anim|xml|raw|font|integer|bool|array|plurals|attr)/([A-Za-z0-9_.]+)""")
    private val ANDROID_REF = Regex("""@android:[A-Za-z0-9_./]+""")
    private val THEME_ATTR = Regex("""\?(?!android:)([A-Za-z0-9_.]+)/([A-Za-z0-9_.]+)""")

    /** Attributes the phone's resource compiler knows; any other android: name is refused by it. */
    val ALLOWED_ANDROID_ATTRS: Set<String> = host.vorv.forge.res.AndroidAttrs.ids.keys -
        setOf("name", "label", "icon", "theme", "exported", "allowBackup", "versionCode",
            "versionName", "minSdkVersion", "targetSdkVersion", "supportsRtl",
            "hardwareAccelerated", "debuggable", "drawable", "color", "shape", "fillColor",
            "strokeColor", "strokeWidth", "pathData", "viewportWidth", "viewportHeight", "src",
            "scaleType", "colorPrimary", "colorAccent", "windowBackground", "statusBarColor",
            "navigationBarColor", "windowLightStatusBar", "textColorPrimary", "windowNoTitle",
            "windowActionBar")

    /** Strings the scaffold writes: app name, each screen title, and the form labels. */
    fun allowedStrings(plan: AppPlan): Set<String> =
        setOf("app_name", "save", "back", "empty_list") + plan.screens.map { "${it.id}_title" }

    val ALLOWED_COLORS = setOf("primary", "accent", "background", "on_primary")
    val ALLOWED_DIMENS = setOf("screen_padding", "title_size", "body_size")
    val ALLOWED_STYLES = setOf("AppTheme")

    /**
     * Things a model layout uses that this app does not have: a library view
     * (androidx/Material), an app: attribute, a theme attribute, or a resource
     * name the scaffold never wrote. The build would fail on the first of
     * these; naming them here lets the layout step fix the layout at once
     * instead of spending a build and a repair call on it.
     */
    fun problems(xml: String, plan: AppPlan): List<String> {
        val out = linkedSetOf<String>()
        // The XML declaration and comments are not elements or attributes.
        val body = xml.replace(Regex("""<\?.*?\?>"""), "").replace(Regex("""<!--.*?-->"""), "")
        // Same parser settings as the phone's resource compiler: a missing
        // xmlns:android or a broken tag is caught here, at the layout step,
        // instead of failing the build later.
        if (body.contains("<!DOCTYPE", ignoreCase = true)) {
            return listOf("document type declarations are not allowed")
        }
        try {
            val factory = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = true
                isExpandEntityReferences = false
            }
            try {
                factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            } catch (_: Exception) {
                // Older platforms reject the feature; the DOCTYPE check above still holds.
            }
            factory.newDocumentBuilder().parse(ByteArrayInputStream(body.toByteArray(Charsets.UTF_8)))
        } catch (e: Exception) {
            return listOf("not valid XML: ${e.message ?: e.javaClass.simpleName}")
        }
        for (tag in TAG.findAll(body).map { it.groupValues[1] }) {
            if (tag in ALLOWED_VIEWS) continue
            if (tag.startsWith("android.widget.") && tag.removePrefix("android.widget.") in ALLOWED_VIEWS) continue
            if (tag == "android.view.View") continue
            out += "view <$tag> is not available (allowed: ${ALLOWED_VIEWS.joinToString()})"
        }
        if (APP_ATTR.containsMatchIn(body)) {
            out += "app: attributes are not available (no ConstraintLayout or Material views)"
        }
        for (m in ATTR.findAll(body)) {
            val attr = m.groupValues[1]
            if (attr == "xmlns" || attr.startsWith("xmlns:")) continue
            if (!attr.startsWith("android:")) {
                if (attr == "package") continue
                out += "attribute \"$attr\" is not in the android namespace (write android:$attr)"
                continue
            }
            val local = attr.removePrefix("android:")
            if (local !in ALLOWED_ANDROID_ATTRS) {
                out += "android:$local is not an attribute this app's compiler knows"
            }
        }
        for (m in ANDROID_REF.findAll(body)) {
            out += "${m.value} is not available (@android: resources are not supported; use the app's own resources or a literal value)"
        }
        for (m in THEME_ATTR.findAll(body)) {
            out += "theme attribute ?${m.groupValues[1]}/${m.groupValues[2]} is not available"
        }
        val strings = allowedStrings(plan)
        // When the plan names res/values/model.xml, the model will write its
        // own strings, colors, dimens and styles there after the layout steps.
        // Their exact names are not in the plan yet, so the build's resource
        // compiler is the judge of those names; other reference types stay closed.
        val modelValues = AppPlan.VALUES_FILE in plan.files
        for (m in RES_REF.findAll(body)) {
            val type = m.groupValues[1]
            val name = m.groupValues[2]
            val ok = when (type) {
                "string" -> modelValues || name in strings
                "color" -> modelValues || name in ALLOWED_COLORS
                "dimen" -> modelValues || name in ALLOWED_DIMENS
                "style" -> modelValues || name in ALLOWED_STYLES
                else -> false
            }
            if (ok) continue
            val has = when (type) {
                "string" -> "it has: ${strings.joinToString()}"
                "color" -> "it has: ${ALLOWED_COLORS.joinToString()}"
                "dimen" -> "it has: ${ALLOWED_DIMENS.joinToString()}"
                "style" -> "it has: ${ALLOWED_STYLES.joinToString()}"
                else -> "it has no @$type/ resources"
            }
            out += "@$type/$name does not exist ($has)"
        }
        return out.toList()
    }
}
