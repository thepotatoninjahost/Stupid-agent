package host.vorv.service

/**
 * Whether Vorv is on screen right now.
 *
 * docs/RULES.md: a finish notice is for when he is NOT looking. While he is
 * looking, the answer appears in the chat and no notification is needed.
 *
 * Set by [host.vorv.MainActivity]'s start/stop, read by the task's own code.
 * One flag, no lifecycle library, because the only writer is the one Activity.
 */
object AppVisibility {
    @Volatile
    var visible: Boolean = false
}
