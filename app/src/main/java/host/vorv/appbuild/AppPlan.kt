package host.vorv.appbuild

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * The plan for one app, as the model must hand it over: strict JSON, fixed keys.
 *
 * The model is the untrusted part of the job. It chooses the name, the slug,
 * the screens, the data fields and the files it will write, all from the
 * owner's request. Nothing here assumes the app is a notes app: any 1 to 8
 * screens with any lowercase ids and any 1 to 6 fields are accepted, and the
 * scaffold ([AppScaffold]) writes an activity, a layout and a store that hold
 * exactly what the plan names.
 *
 * A plan that does not match this shape is refused with one sentence, and the
 * job asks the model once more. A plan is never invented by app code.
 */
data class AppPlan(
    val name: String,
    val slug: String,
    val screens: List<AppScreen>,
    val dataFields: List<String>,
    val files: List<String>,
) {
    /** Order 9: true when the model designed each screen with a role. */
    val adaptive: Boolean get() = screens.isNotEmpty() && screens.all { it.role != null }

    /**
     * Order 11: true when the model writes every app file itself, including
     * Main.kt, the other activities and every layout. The old scaffold route
     * is kept only to read jobs saved before this order.
     */
    val modelOwned: Boolean get() = files.contains(MAIN_FILE)

    /** The layout this screen's activity inflates. */
    fun layoutFor(screen: AppScreen): String = "res/layout/activity_${screen.id}.xml"

    /** The activity class for a screen: the launcher is Main, others are <Id>Activity. */
    fun activityClass(screen: AppScreen): String =
        if (screen.id == screens.first().id) "Main" else pascal(screen.id) + "Activity"

    /** The Kotlin file app code writes for this screen's activity. */
    fun activityFile(screen: AppScreen): String = activityClass(screen) + ".kt"

    /** The plan as the strict JSON it came in, so a killed job can read it back. */
    fun json(): String = JsonObject().apply {
        addProperty("name", name)
        addProperty("slug", slug)
        add("screens", JsonArray().apply {
            screens.forEach { s ->
                add(JsonObject().apply {
                    addProperty("id", s.id)
                    addProperty("title", s.title)
                    s.role?.let { addProperty("role", it) }
                    s.filter?.let { addProperty("filter", it) }
                })
            }
        })
        add("data_fields", JsonArray().apply { dataFields.forEach { add(it) } })
        add("files", JsonArray().apply { files.forEach { add(it) } })
    }.toString()

    companion object {
        /** The one file the model must write. Extra files may follow it. */
        const val REQUIRED_FILE = "Screens.kt"

        /** Order 11: the launcher class the model must write itself. */
        const val MAIN_FILE = "Main.kt"

        /** The model's values file: extra strings and colors, never a takeover. */
        const val VALUES_FILE = "res/values/model.xml"

        /** The model's manifest fragment: extra activities only. */
        const val MANIFEST_EXTRA = "Manifest.extra.xml"

        const val MIN_SCREENS = 1
        const val MAX_SCREENS = 8
        /** Order 11: a model-written app may hold up to 12 screens. */
        const val MAX_MODEL_SCREENS = 12
        const val MAX_FILES = 16
        /** Order 11: one class and one layout per screen needs more than 16. */
        const val MAX_MODEL_FILES = 24
        const val MIN_FIELDS = 1
        const val MAX_FIELDS = 6

        private val NAME = Regex("""^[A-Za-z][A-Za-z0-9 _-]{0,23}$""")
        private val SLUG = Regex("""^[a-z][a-z0-9_]{0,23}$""")
        private val SCREEN_ID = Regex("""^[a-z][a-z0-9_]{0,15}$""")
        private val FIELD = Regex("""^[a-z][A-Za-z0-9_]{0,19}$""")
        private val FILTER = Regex("""^[a-z][a-z0-9_]{0,19}$""")
        val ROLES = setOf("home", "list", "add", "edit", "report", "plain")
        private val KOTLIN_FILE = Regex("""^[A-Z][A-Za-z0-9_]{0,24}\.kt$""")
        private val RES_FILE = Regex("""^res/(layout/activity_[a-z0-9_]+\.xml|values/model\.xml)$""")

        private val KOTLIN_KEYWORDS = setOf(
            "as", "break", "class", "continue", "do", "else", "false", "for", "fun", "if",
            "in", "interface", "is", "null", "object", "package", "return", "super", "this",
            "throw", "true", "try", "typealias", "typeof", "val", "var", "when", "while",
        )

        fun pascal(id: String): String =
            id.split('_').joinToString("") { part -> part.replaceFirstChar { it.uppercase() } }

        /**
         * Strict: every key present, no others, every value the right type and
         * inside its cap. Markdown fences are tolerated because cloud models
         * add them; the JSON inside is still checked key by key.
         */
        fun parse(
            raw: String,
            requireRoles: Boolean = false,
            allowModelFiles: Boolean = false,
            requireModelOwned: Boolean = false,
        ): Result {
            val text = stripFences(raw)
            val start = text.indexOf('{')
            val end = text.lastIndexOf('}')
            if (start < 0 || end <= start) return Result.Bad("the reply held no JSON object")
            val parsed = try {
                JsonParser.parseString(text.substring(start, end + 1))
            } catch (e: Exception) {
                return Result.Bad("the reply was not readable JSON: ${e.message ?: "parse error"}")
            }
            val root = parsed as? JsonObject
                ?: return Result.Bad("the reply was not a JSON object")

            val keys = root.keySet()
            val wanted = setOf("name", "slug", "screens", "data_fields", "files")
            if (keys != wanted) {
                val missing = (wanted - keys).sorted()
                val extra = (keys - wanted).sorted()
                return Result.Bad(
                    buildString {
                        append("the plan has the wrong keys")
                        if (missing.isNotEmpty()) append("; missing: ${missing.joinToString()}")
                        if (extra.isNotEmpty()) append("; not allowed: ${extra.joinToString()}")
                    },
                )
            }

            val name = text(root, "name") ?: return Result.Bad("name is missing or not text")
            if (!NAME.matches(name)) {
                return Result.Bad("name must start with a letter and be 1-24 letters, digits, spaces, _ or -")
            }
            val slug = text(root, "slug") ?: return Result.Bad("slug is missing or not text")
            if (!SLUG.matches(slug)) {
                return Result.Bad("slug must start with a lower-case letter and be 1-24 of a-z, 0-9, _")
            }

            val screensElement = root.get("screens")
            if (screensElement == null || !screensElement.isJsonArray) {
                return Result.Bad("screens must be a list of screens")
            }
            val screensJson = screensElement.asJsonArray
            if (screensJson.size() < MIN_SCREENS) {
                return Result.Bad("screens must hold at least $MIN_SCREENS screen")
            }
            val maxScreens = if (allowModelFiles) MAX_MODEL_SCREENS else MAX_SCREENS
            if (screensJson.size() > maxScreens) {
                return Result.Bad("screens must hold at most $maxScreens screens")
            }
            val screens = mutableListOf<AppScreen>()
            val seenIds = mutableSetOf<String>()
            for (i in 0 until screensJson.size()) {
                val item = screensJson.get(i).takeIf { it.isJsonObject }?.asJsonObject
                    ?: return Result.Bad("screen ${i + 1} is not an object")
                val extra = item.keySet() - setOf("id", "title", "role", "filter")
                if (extra.isNotEmpty()) {
                    return Result.Bad(
                        "screen ${i + 1} has keys this plan does not allow: ${extra.sorted().joinToString()}",
                    )
                }
                val id = text(item, "id") ?: return Result.Bad("screen ${i + 1} has no id")
                if (!SCREEN_ID.matches(id)) {
                    return Result.Bad(
                        "screen ${i + 1} id \"$id\" must start with a lower-case letter and be " +
                            "1-16 of a-z, 0-9, _",
                    )
                }
                if (!seenIds.add(id)) {
                    return Result.Bad("screen ${i + 1} repeats the id \"$id\"")
                }
                val title = text(item, "title") ?: return Result.Bad("screen ${i + 1} has no title")
                if (!NAME.matches(title)) {
                    return Result.Bad("screen ${i + 1} title must be 1-24 letters, digits, spaces, _ or -")
                }
                val role = text(item, "role")?.takeIf { it.isNotEmpty() }
                if (role != null && role !in ROLES) {
                    return Result.Bad(
                        "screen ${i + 1} role \"$role\" is not one of ${ROLES.sorted().joinToString()}",
                    )
                }
                val filter = text(item, "filter")?.takeIf { it.isNotEmpty() }
                if (filter != null) {
                    if (role != "list") {
                        return Result.Bad("screen ${i + 1} has a filter, so its role must be list")
                    }
                    if (!FILTER.matches(filter)) {
                        return Result.Bad(
                            "screen ${i + 1} filter \"$filter\" must be 1-20 of a-z, 0-9, _",
                        )
                    }
                }
                screens += AppScreen(id, title, role, filter)
            }
            if ((requireRoles || screens.any { it.role != null }) && screens.any { it.role == null }) {
                val missing = screens.filter { it.role == null }.joinToString(", ") { it.id }
                return Result.Bad(
                    "every screen needs a role (home, list, add, edit, report or plain); missing for: $missing",
                )
            }
            val classNames = screens.map { pascal(it.id) + "Activity" }
            if (classNames.toSet().size != classNames.size) {
                return Result.Bad("two screens have ids that make the same activity class name")
            }

            val fieldsElement = root.get("data_fields")
            if (fieldsElement == null || !fieldsElement.isJsonArray) {
                return Result.Bad("data_fields must be a list of field names")
            }
            val fields = fieldsElement.asJsonArray.mapNotNull {
                it.takeIf { e -> e.isJsonPrimitive && e.asJsonPrimitive.isString }?.asString
            }
            if (fields.size != fieldsElement.asJsonArray.size()) {
                return Result.Bad("every data_fields entry must be a text field name")
            }
            if (fields.size < MIN_FIELDS) {
                return Result.Bad("data_fields must name at least $MIN_FIELDS field")
            }
            if (fields.size > MAX_FIELDS) {
                return Result.Bad("data_fields must name at most $MAX_FIELDS fields")
            }
            if (fields.toSet().size != fields.size) {
                return Result.Bad("data_fields repeats a field name")
            }
            for (field in fields) {
                if (!FIELD.matches(field)) {
                    return Result.Bad(
                        "data field \"$field\" must start with a lower-case letter and be 1-20 of " +
                            "a-z, A-Z, 0-9, _",
                    )
                }
                if (field == "id") {
                    return Result.Bad("data field \"id\" is reserved for the entry's own id")
                }
                if (field in KOTLIN_KEYWORDS) {
                    return Result.Bad("data field \"$field\" is a Kotlin keyword")
                }
            }

            val filesElement = root.get("files")
            if (filesElement == null || !filesElement.isJsonArray) {
                return Result.Bad("files must be a list of file names")
            }
            val files = filesElement.asJsonArray.mapNotNull {
                it.takeIf { e -> e.isJsonPrimitive && e.asJsonPrimitive.isString }?.asString
            }
            val maxFiles = if (allowModelFiles || requireModelOwned) MAX_MODEL_FILES else MAX_FILES
            if (files.isEmpty() || files.size > maxFiles) {
                return Result.Bad("files must name 1 to $maxFiles files")
            }
            if (requireModelOwned) {
                if (files.first() != MAIN_FILE) {
                    return Result.Bad("files must start with $MAIN_FILE so the launcher comes from the model")
                }
            } else if (files.first() != REQUIRED_FILE && files.first() != MAIN_FILE) {
                return Result.Bad("files must start with $REQUIRED_FILE or $MAIN_FILE")
            }
            if (files.toSet().size != files.size) {
                return Result.Bad("files repeats a name")
            }
            val allowedLayouts = screens.map { "res/layout/activity_${it.id}.xml" }.toSet()
            val scaffold = scaffoldFiles(screens)
            for (file in files) {
                val ok = if (allowModelFiles) {
                    file == REQUIRED_FILE ||
                        file == VALUES_FILE ||
                        file == MANIFEST_EXTRA ||
                        (file in allowedLayouts) ||
                        KOTLIN_FILE.matches(file)
                } else {
                    file == REQUIRED_FILE ||
                        file == VALUES_FILE ||
                        file == MANIFEST_EXTRA ||
                        (file in allowedLayouts) ||
                        (KOTLIN_FILE.matches(file) && file !in scaffold)
                }
                if (!ok) {
                    return Result.Bad(
                        "\"$file\" is not a file this plan allows: a layout for one of its screens, " +
                            "$VALUES_FILE, $MANIFEST_EXTRA, or a Kotlin class file",
                    )
                }
            }
            if (requireModelOwned) {
                if (MAIN_FILE !in files) {
                    return Result.Bad(
                        "files must include $MAIN_FILE: the model writes the launcher class host.vorv.app.Main itself",
                    )
                }
                val layouts = screens.map { "res/layout/activity_${it.id}.xml" }
                val missing = layouts.filterNot { it in files }
                if (missing.isNotEmpty()) {
                    return Result.Bad("files must include the layout for every screen; missing: ${missing.joinToString()}")
                }
            }
            return Result.Ok(AppPlan(name, slug, screens, fields, files))
        }

        /** The Kotlin files app code writes for these screens: Main, Store and one per other screen. */
        fun scaffoldFiles(screens: List<AppScreen>): Set<String> {
            val files = mutableSetOf("Main.kt", "Store.kt")
            for (screen in screens.drop(1)) files += pascal(screen.id) + "Activity.kt"
            return files
        }

        /** The exact JSON shape, inside the model's request. Screens and fields come from the request. */
        fun schemaText(): String = """
            {
              "name": "one to three word app name",
              "slug": "lower_case_name, 1-24 chars, starts with a letter",
              "screens": [
                {"id": "home",    "title": "the words on the first screen", "role": "home"},
                {"id": "items",   "title": "Items", "role": "list", "filter": "item"},
                {"id": "add",     "title": "Add Item", "role": "add"},
                {"id": "edit",    "title": "Edit Item", "role": "edit"},
                {"id": "summary", "title": "Summary", "role": "report"}
              ],
              "data_fields": ["kind", "name", "count", "note"],
              "files": ["Main.kt", "Store.kt", "ItemsActivity.kt", "AddActivity.kt", "EditActivity.kt",
                        "SummaryActivity.kt", "res/layout/activity_home.xml", "res/layout/activity_items.xml",
                        "res/layout/activity_add.xml", "res/layout/activity_edit.xml",
                        "res/layout/activity_summary.xml"]
            }
        """.trimIndent() + """

            The owner forbids money-management, expense-tracker, budget and ledger apps.
            Never plan one, even when asked; choose the app the owner's sentence names.
            screens: 1 to 12 screens. The first one is the launcher. Every id is
            lower-case letters, digits and _ (like calc, history, add_item).
            Every screen has a role that says what it does:
              home   = launcher and dashboard; first screen
              list   = shows saved records; add "filter":"<value>" to show only records
                       whose kind field equals that value
              add    = a form that adds a record
              edit   = a form that edits a record chosen from a list
              report = a summary screen that adds up saved records
              plain  = any other screen
            data_fields: 1 to 6 names for the fields each entry holds (like
            expression, result, title, body). Not "id" and not a Kotlin keyword.
            Choose fields that fit the request (for example a workout tracker might use
            kind, name, sets, reps, weight, date).
            files: 1 to 16 names. Main.kt (the launcher class host.vorv.app.Main), every other
            Kotlin class you will write, and one layout for every screen
            (res/layout/activity_<screen id>.xml). Add res/values/model.xml or
            Manifest.extra.xml ONLY when the owner's request truly needs it; most apps need
            none of them. If you do add res/values/model.xml, never redefine a name the app
            already has (app_name, save, back, empty_list, screen titles, primary, accent,
            background, on_primary, screen_padding, title_size, body_size).
        """

        private fun text(obj: JsonObject, key: String): String? =
            obj.get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString?.trim()

        internal fun stripFences(raw: String): String {
            var text = raw.trim()
            if (text.startsWith("```")) {
                text = text.removePrefix("```")
                if (text.startsWith("json")) text = text.removePrefix("json")
                if (text.endsWith("```")) text = text.removeSuffix("```")
            }
            return text.trim()
        }
    }

    sealed interface Result {
        data class Ok(val plan: AppPlan) : Result
        data class Bad(val reason: String) : Result
    }
}

data class AppScreen(
    val id: String,
    val title: String,
    /** Order 9: home, list, add, edit, report or plain; null means an older plan. */
    val role: String? = null,
    /** For a list screen: show only entries whose kind field equals this value. */
    val filter: String? = null,
)
