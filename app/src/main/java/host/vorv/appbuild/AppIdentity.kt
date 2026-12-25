package host.vorv.appbuild

/**
 * The package name and label one built app gets.
 *
 * Without this every app Vorv builds installs as `host.vorv.app`, so app two
 * replaces app one and takes its data with it (`docs/PLAN-INDEPENDENT-APPS.md`).
 * The id is derived from the project folder, never guessed from a model's
 * words, so the same project always rebuilds as an update of itself.
 *
 * Rules from Android's own documentation: an application id has at least two
 * segments, each starts with a letter, and only letters, digits and `_` appear.
 * The fixed `host.vorv.app.` prefix satisfies the segments; the slug is forced
 * into the allowed alphabet and cut to 24 characters.
 */
object AppIdentity {

    const val PREFIX = "host.vorv.app"

    /** The launcher class. It never changes: the template names it. */
    const val LAUNCHER_CLASS = "host.vorv.app.Main"

    data class Identity(val packageName: String, val label: String)

    fun slug(projectName: String): String {
        val mapped = buildString {
            for (c in projectName.lowercase()) {
                append(if (c in 'a'..'z' || c in '0'..'9' || c == '_') c else '_')
            }
        }
        var s = mapped.replace(Regex("_+"), "_").trim('_')
        if (s.isEmpty()) s = "app"
        if (!s[0].isLetter()) s = "a$s"
        s = s.take(24).trimEnd('_')
        return if (s.isEmpty()) "app" else s
    }

    fun label(projectName: String): String {
        val words = projectName.trim()
            .replace(Regex("[_\\-]+"), " ")
            .split(' ')
            .filter { it.isNotBlank() }
            .map { w -> w.replaceFirstChar { it.uppercase() } }
        val text = words.joinToString(" ").take(40).trim()
        return if (text.isEmpty()) "Vorv app" else text
    }

    fun derive(projectName: String): Identity =
        Identity("$PREFIX.${slug(projectName)}", label(projectName))

    fun validPackage(id: String): Boolean {
        val segments = id.split('.')
        if (segments.size < 2) return false
        return segments.all { seg ->
            seg.isNotEmpty() && seg[0].isLetter() && seg.all { it.isLetterOrDigit() || it == '_' }
        }
    }

    /**
     * A second project must not take a package another project already owns.
     * A refusal is the honest answer: the alternative is app two silently
     * taking over app one's data, which is the defect this file exists for.
     */
    fun claim(registry: Map<String, String>, identity: Identity, project: String): Claim {
        val owner = registry[identity.packageName]
        return when {
            owner == null -> Claim.Allowed(identity)
            owner == project -> Claim.Allowed(identity)
            else -> Claim.Refused(
                "app id ${identity.packageName} is already used by project \"$owner\". " +
                    "Rename this project, or name a different app.",
            )
        }
    }

    sealed interface Claim {
        data class Allowed(val identity: Identity) : Claim
        data class Refused(val reason: String) : Claim
    }
}
