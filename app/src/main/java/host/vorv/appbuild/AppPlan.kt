package host.vorv.appbuild

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * The plan for one app, as the model must hand it over: strict JSON, fixed keys.
 *
 * The model is the untrusted part of the job. It may choose a name, a slug, the
 * screen titles and which files it will write. Everything else — the
 * activities, the layouts, the store, the resources, the icon and the test
 * steps — is app code ([AppScaffold]) or fixed here. A plan that does not match
 * this shape is refused with one sentence, and the job asks the model once more.
 *
 * Slice 2 widens slice 1's three screens to a launcher plus at least three more:
 * `home` (the list), `add`, `detail`, then `extra_1` … as many as the app has,
 * up to eight screens. Every screen is an activity with its own layout.
 */
data class AppPlan(
    val name: String,
    val slug: String,
    val screens: List<AppScreen>,
    val dataFields: List<String>,
    val files: List<String>,
) {
    val homeTitle: String get() = screens[0].title
    val addTitle: String get() = screens[1].title
    val detailTitle: String get() = screens[2].title

    /** The model's extra screens, after detail. */
    val extraScreens: List<AppScreen> get() = screens.drop(3)

    /** The layout this screen's activity inflates. */
    fun layoutFor(screen: AppScreen): String = "res/layout/activity_${screen.id}.xml"

    /** The plan as the strict JSON it came in, so a killed job can read it back. */
    fun json(): String = JsonObject().apply {
        addProperty("name", name)
        addProperty("slug", slug)
        add("screens", JsonArray().apply {
            screens.forEach { s ->
                add(JsonObject().apply { addProperty("id", s.id); addProperty("title", s.title) })
            }
        })
        add("data_fields", JsonArray().apply { dataFields.forEach { add(it) } })
        add("files", JsonArray().apply { files.forEach { add(it) } })
    }.toString()

    companion object {
        /** The three screens every app has, in the order the scaffold renders them. */
        val SCREEN_IDS = listOf("home", "add", "detail")

        /** The two data fields this slice's store writes. */
        val DATA_FIELDS = listOf("title", "body")

        /** The one file the model must write. Extra files may follow it. */
        const val REQUIRED_FILE = "Screens.kt"

        /** The model's values file: extra strings and colors, never a takeover. */
        const val VALUES_FILE = "res/values/model.xml"

        /** The model's manifest fragment: extra activities only. */
        const val MANIFEST_EXTRA = "Manifest.extra.xml"

        const val MIN_SCREENS = 4
        const val MAX_SCREENS = 8

        /** Files app code writes; the model may not take them over. */
        val SCAFFOLD_FILES = setOf(
            "Main.kt", "Store.kt", "AddActivity.kt", "DetailActivity.kt", "AndroidManifest.xml",
        )

        private val NAME = Regex("""^[A-Za-z][A-Za-z0-9 _-]{0,23}$""")
        private val SLUG = Regex("""^[a-z][a-z0-9_]{0,23}$""")
        private val KOTLIN_FILE = Regex("""^[A-Z][A-Za-z0-9_]{0,24}\.kt$""")
        private val RES_FILE = Regex("""^res/(layout/activity_[a-z0-9_]+\.xml|values/model\.xml)$""")

        /**
         * Strict: every key present, no others, every value the right type and
         * inside its cap. Markdown fences are tolerated because cloud models
         * add them; the JSON inside is still checked key by key.
         */
        fun parse(raw: String): Result {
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
                return Result.Bad(
                    "screens must hold at least four screens: home, add, detail and one more",
                )
            }
            if (screensJson.size() > MAX_SCREENS) {
                return Result.Bad("screens must hold at most $MAX_SCREENS screens")
            }
            val screens = mutableListOf<AppScreen>()
            for (i in 0 until screensJson.size()) {
                val item = screensJson.get(i).takeIf { it.isJsonObject }?.asJsonObject
                    ?: return Result.Bad("screen ${i + 1} is not an object")
                if (item.keySet() != setOf("id", "title")) {
                    return Result.Bad("screen ${i + 1} must hold only id and title")
                }
                val id = text(item, "id") ?: return Result.Bad("screen ${i + 1} has no id")
                val want = if (i < SCREEN_IDS.size) SCREEN_IDS[i] else "extra_${i - SCREEN_IDS.size + 1}"
                if (id != want) {
                    return Result.Bad("screen ${i + 1} must have id \"$want\", not \"$id\"")
                }
                val title = text(item, "title") ?: return Result.Bad("screen ${i + 1} has no title")
                if (!NAME.matches(title)) {
                    return Result.Bad("screen ${i + 1} title must be 1-24 letters, digits, spaces, _ or -")
                }
                screens += AppScreen(id, title)
            }

            val fieldsElement = root.get("data_fields")
            if (fieldsElement == null || !fieldsElement.isJsonArray) {
                return Result.Bad("data_fields must be a list of field names")
            }
            val fields = fieldsElement.asJsonArray.mapNotNull {
                it.takeIf { e -> e.isJsonPrimitive && e.asJsonPrimitive.isString }?.asString
            }
            if (fields != DATA_FIELDS) {
                return Result.Bad("data_fields must be exactly [\"title\", \"body\"]")
            }

            val filesElement = root.get("files")
            if (filesElement == null || !filesElement.isJsonArray) {
                return Result.Bad("files must be a list of file names")
            }
            val files = filesElement.asJsonArray.mapNotNull {
                it.takeIf { e -> e.isJsonPrimitive && e.asJsonPrimitive.isString }?.asString
            }
            if (files.isEmpty() || files.size > 8) {
                return Result.Bad("files must name 1 to 8 files")
            }
            if (files.first() != REQUIRED_FILE) {
                return Result.Bad("files must start with $REQUIRED_FILE")
            }
            if (files.toSet().size != files.size) {
                return Result.Bad("files repeats a name")
            }
            val allowedLayouts = screens.map { "res/layout/activity_${it.id}.xml" }.toSet()
            for (file in files) {
                val ok = file == REQUIRED_FILE ||
                    file == VALUES_FILE ||
                    file == MANIFEST_EXTRA ||
                    (file in allowedLayouts) ||
                    (KOTLIN_FILE.matches(file) && file !in scaffoldFiles(screens))
                if (!ok) {
                    return Result.Bad(
                        "\"$file\" is not a file this plan allows: a layout for one of its screens, " +
                            "$VALUES_FILE, $MANIFEST_EXTRA, or a Kotlin class file",
                    )
                }
            }
            return Result.Ok(AppPlan(name, slug, screens, fields, files))
        }

        /** The Kotlin files app code writes for these screens. */
        fun scaffoldFiles(screens: List<AppScreen>): Set<String> {
            val files = mutableSetOf("Main.kt", "Store.kt", "AddActivity.kt", "DetailActivity.kt")
            for (screen in screens.drop(3)) {
                files += "${screen.id.split('_').joinToString("") { it.replaceFirstChar { c -> c.uppercase() } }}Activity.kt"
            }
            return files
        }

        /**
         * A plan app code makes when the model will not produce one twice.
         *
         * His rule: a job does not stop with a refusal. The name and the four
         * screens are choices Vorv can make; the card says who made them.
         */
        fun fallback(sentence: String): AppPlan {
            val words = Regex("[^A-Za-z0-9 ]+").replace(sentence, " ")
                .split(' ').filter { it.isNotBlank() }
            val skip = setOf(
                "make", "me", "a", "an", "the", "build", "create", "write", "code", "develop",
                "app", "application", "with", "and", "for", "please", "my", "that", "new",
            )
            val picked = words.filterNot { it.lowercase() in skip }.take(3)
            val raw = (picked.ifEmpty { listOf("Notes") })
                .joinToString(" ") { it.replaceFirstChar { c -> c.uppercase() } }
                .take(24)
            val name = if (NAME.matches(raw)) raw else "Notes"
            val slug = name.lowercase().filter { it in 'a'..'z' || it in '0'..'9' }.take(24).ifBlank { "app" }
            return AppPlan(
                name = name,
                slug = slug,
                screens = listOf(
                    AppScreen("home", name),
                    AppScreen("add", "New note"),
                    AppScreen("detail", "One note"),
                    AppScreen("extra_1", "About"),
                ),
                dataFields = DATA_FIELDS,
                files = listOf(REQUIRED_FILE),
            )
        }

        /** The exact JSON shape, inside the model's request. */
        fun schemaText(): String = """
            {
              "name": "one to three word app name",
              "slug": "lower_case_name, 1-24 chars, starts with a letter",
              "screens": [
                {"id": "home",    "title": "the words on the first screen"},
                {"id": "add",     "title": "the words on the add screen"},
                {"id": "detail",  "title": "the words on the item screen"},
                {"id": "extra_1", "title": "the words on one more screen"}
              ],
              "data_fields": ["title", "body"],
              "files": ["Screens.kt", "res/layout/activity_home.xml", "ExtraInfo.kt"]
            }
        """.trimIndent()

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

data class AppScreen(val id: String, val title: String)
