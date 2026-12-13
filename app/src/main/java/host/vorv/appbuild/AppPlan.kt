package host.vorv.appbuild

import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * The plan for one app, as the model must hand it over: strict JSON, fixed keys.
 *
 * The model is the untrusted part of the job. It may only choose a name, a slug,
 * three screen titles, two field names and which files it will write. Everything
 * else — the activity, the views, the store, the test steps — is app code
 * ([AppScaffold]) or fixed here. A plan that does not match this shape is
 * refused with one sentence, and the job asks the model once more.
 *
 * Slice 1 is deliberately narrow: a notes app with home / add / detail, the
 * data fields `title` and `body`, and one required model file `Screens.kt`.
 * A wider shape would need its own scaffold, and pretending otherwise would
 * let the model promise screens app code cannot render.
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

    companion object {
        /** The three screen ids, in the order the scaffold renders them. */
        val SCREEN_IDS = listOf("home", "add", "detail")

        /** The two data fields this slice's store writes. */
        val DATA_FIELDS = listOf("title", "body")

        /** The one file the model must write. Extra files may follow it. */
        const val REQUIRED_FILE = "Screens.kt"

        /** Files app code writes; the model may not take them over. */
        val SCAFFOLD_FILES = setOf("Main.kt", "Store.kt")

        private val NAME = Regex("""^[A-Za-z][A-Za-z0-9 _-]{0,23}$""")
        private val SLUG = Regex("""^[a-z][a-z0-9_]{0,23}$""")
        private val FILE = Regex("""^[A-Z][A-Za-z0-9_]{0,30}\.kt$""")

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
                return Result.Bad("screens must be a list of three screens")
            }
            val screensJson = screensElement.asJsonArray
            if (screensJson.size() != SCREEN_IDS.size) {
                return Result.Bad("screens must hold exactly three screens: home, add, detail")
            }
            val screens = mutableListOf<AppScreen>()
            for (i in SCREEN_IDS.indices) {
                val item = screensJson.get(i).takeIf { it.isJsonObject }?.asJsonObject
                    ?: return Result.Bad("screen ${i + 1} is not an object")
                if (item.keySet() != setOf("id", "title")) {
                    return Result.Bad("screen ${i + 1} must hold only id and title")
                }
                val id = text(item, "id") ?: return Result.Bad("screen ${i + 1} has no id")
                if (id != SCREEN_IDS[i]) {
                    return Result.Bad("screen ${i + 1} must have id \"${SCREEN_IDS[i]}\", not \"$id\"")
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
                return Result.Bad("files must be a list of Kotlin file names")
            }
            val files = filesElement.asJsonArray.mapNotNull {
                it.takeIf { e -> e.isJsonPrimitive && e.asJsonPrimitive.isString }?.asString
            }
            if (files.isEmpty() || files.size > 4) {
                return Result.Bad("files must name 1 to 4 files")
            }
            if (files.first() != REQUIRED_FILE) {
                return Result.Bad("files must start with $REQUIRED_FILE")
            }
            if (files.toSet().size != files.size) {
                return Result.Bad("files repeats a name")
            }
            for (file in files) {
                if (!FILE.matches(file)) {
                    return Result.Bad("file \"$file\" is not a Kotlin file name like Screens.kt")
                }
                if (file in SCAFFOLD_FILES) {
                    return Result.Bad("$file is written by app code and cannot be planned")
                }
            }
            return Result.Ok(AppPlan(name, slug, screens, fields, files))
        }

        /** The exact JSON shape, inside the model's request. */
        fun schemaText(): String = """
            {
              "name": "one to three word app name",
              "slug": "lower_case_name, 1-24 chars, starts with a letter",
              "screens": [
                {"id": "home",   "title": "the words on the first screen"},
                {"id": "add",    "title": "the words on the add screen"},
                {"id": "detail", "title": "the words on the item screen"}
              ],
              "data_fields": ["title", "body"],
              "files": ["Screens.kt"]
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
