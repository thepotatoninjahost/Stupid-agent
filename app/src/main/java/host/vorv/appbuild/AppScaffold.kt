package host.vorv.appbuild

/**
 * The files app code writes, and the exact contract the model must satisfy.
 *
 * The activity, the views and the JSON store are deterministic app code: they
 * are not model output, so a weak reply cannot corrupt navigation or the data
 * file. The model writes `Screens.kt`, which fills the three screen bodies with
 * real Android views and the plan's labels.
 *
 * The launcher class stays `host.vorv.app.Main` because the template manifest
 * names it; only the app's identity changes (see [Axml] and [AppIdentity]).
 */
object AppScaffold {

    data class ScaffoldFile(val name: String, val text: String)

    fun files(plan: AppPlan): List<ScaffoldFile> = listOf(
        ScaffoldFile("Main.kt", main(plan)),
        ScaffoldFile("Store.kt", store()),
    )

    /**
     * The brief for `Screens.kt`, in the model's request. It names every method,
     * every label and the views the screen test looks for, so a reply that
     * invents its own shape fails at the build instead of at the owner's phone.
     */
    fun spec(plan: AppPlan): String = """
        Write ONE Kotlin file named ${AppPlan.REQUIRED_FILE} in package host.vorv.app.

        It must declare exactly this object, with these signatures:

        package host.vorv.app

        import android.app.Activity
        import android.widget.LinearLayout

        object Screens {
            fun home(activity: Activity, body: LinearLayout, notes: List<Note>, onAdd: () -> Unit, onOpen: (String) -> Unit)
            fun add(activity: Activity, body: LinearLayout, onSave: (String, String) -> Unit)
            fun detail(activity: Activity, body: LinearLayout, note: Note, onDelete: () -> Unit)
        }

        Rules:
        - Use real android.view widgets only: android.widget.TextView, android.widget.Button,
          android.widget.EditText. Create them with `TextView(activity)`, `Button(activity)`,
          `EditText(activity)`, set `.text = "..."`, and `body.addView(view)`. Never draw text on a Canvas.
        - home: add a Button with text exactly "Add" that calls onAdd(). Show every note title as
          its own Button (text = note.title); tapping it calls onOpen(note.id). If the list is empty,
          add a TextView with text "No notes yet".
        - add: add an EditText with hint exactly "Title", one with hint exactly "Body", and a
          Button with text exactly "Save". Save calls onSave(title.text.toString(), body.text.toString()).
        - detail: show note.title in a TextView and note.body in a TextView, and a Button with
          text exactly "Delete" that calls onDelete().
        - The data class Note is already written for you: Note(id: String, title: String, body: String).
        - No other imports besides android.app.Activity, android.widget.*, and android.view.View if needed.
        - Return the file content only. No markdown fence, no explanation.

        The three screen titles app code prints above your content are:
        home = "${plan.homeTitle}", add = "${plan.addTitle}", detail = "${plan.detailTitle}".
    """.trimIndent()

    private fun main(plan: AppPlan): String = """
        package host.vorv.app

        import android.app.Activity
        import android.os.Bundle
        import android.widget.LinearLayout
        import android.widget.TextView

        /**
         * The activity for ${plan.name}. Written by app code, not by the model.
         * Screen switching and the store are fixed; Screens.kt fills the bodies.
         */
        class Main : Activity() {
            private lateinit var store: Store
            private lateinit var body: LinearLayout
            private var openId: String = ""

            override fun onCreate(savedInstanceState: Bundle?) {
                super.onCreate(savedInstanceState)
                store = Store(this)
                show("home")
            }

            fun show(screen: String) {
                val root = LinearLayout(this)
                root.orientation = LinearLayout.VERTICAL
                root.setPadding(32, 64, 32, 32)
                val title = TextView(this)
                title.text = when (screen) {
                    "add" -> "${plan.addTitle}"
                    "detail" -> "${plan.detailTitle}"
                    else -> "${plan.homeTitle}"
                }
                title.textSize = 26f
                root.addView(title)
                body = LinearLayout(this)
                body.orientation = LinearLayout.VERTICAL
                root.addView(body)
                when (screen) {
                    "add" -> Screens.add(this, body) { titleText, bodyText ->
                        store.add(titleText, bodyText)
                        show("home")
                    }
                    "detail" -> {
                        val note = store.get(openId)
                        if (note == null) {
                            show("home")
                        } else {
                            Screens.detail(this, body, note) {
                                store.delete(note.id)
                                openId = ""
                                show("home")
                            }
                        }
                    }
                    else -> {
                        Screens.home(this, body, store.all(), { show("add") }) { id ->
                            openId = id
                            show("detail")
                        }
                    }
                }
                setContentView(root)
            }
        }
    """.trimIndent() + "\n"

    private fun store(): String = """
        package host.vorv.app

        import android.content.Context
        import org.json.JSONArray
        import org.json.JSONObject
        import java.io.File
        import java.util.UUID

        /** One note. Written by app code, not by the model. */
        data class Note(val id: String, val title: String, val body: String)

        /**
         * The app's own data: one JSON file in its private folder, reloaded on
         * every read, so the list survives leaving the app.
         */
        class Store(context: Context) {
            private val file = File(context.filesDir, "notes.json")

            fun all(): List<Note> = read()

            fun get(id: String): Note? = read().firstOrNull { it.id == id }

            fun add(title: String, body: String): Note {
                val note = Note(UUID.randomUUID().toString(), title, body)
                write(read() + note)
                return note
            }

            fun delete(id: String) {
                write(read().filterNot { it.id == id })
            }

            private fun read(): List<Note> = try {
                if (!file.isFile) emptyList() else {
                    val array = JSONArray(file.readText())
                    (0 until array.length()).map { i ->
                        val item = array.getJSONObject(i)
                        Note(item.getString("id"), item.getString("title"), item.getString("body"))
                    }
                }
            } catch (e: Exception) {
                emptyList()
            }

            private fun write(notes: List<Note>) {
                val array = JSONArray()
                for (note in notes) {
                    array.put(
                        JSONObject()
                            .put("id", note.id)
                            .put("title", note.title)
                            .put("body", note.body),
                    )
                }
                file.parentFile?.mkdirs()
                val temp = File(file.parentFile, file.name + ".new")
                temp.writeText(array.toString())
                if (!temp.renameTo(file)) {
                    file.writeText(array.toString())
                    temp.delete()
                }
            }
        }
    """.trimIndent() + "\n"
}
