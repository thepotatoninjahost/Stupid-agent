package host.vorv.appbuild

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
}
