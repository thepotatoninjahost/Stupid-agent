package host.vorv.computer

import android.content.Context
import com.chaquo.python.Python
import host.vorv.forge.ForgeProbe
import java.io.File

/**
 * Wires the computer to this device and answers the only question the rest of
 * the app should ask: what can I actually run right now?
 *
 * This replaces `TermuxProbe`. There is nothing to install, no permission to
 * grant and no second app involved: the JavaScript engine is in the APK, the
 * Python interpreter is in the APK, and the compiler payload — when bundled —
 * is verified by sha256 before it is ever used.
 */
object ComputerProbe {

    data class Capability(val id: String, val ready: Boolean, val detail: String)

    fun home(context: Context): ComputerHome = ComputerHome(File(context.filesDir, "computer"))

    suspend fun capabilities(context: Context): List<Capability> =
        capabilities({ pythonStarted(context) }, { ForgeProbe.readinessError(context) })

    /**
     * One question per engine. The old build called pythonStarted() twice
     * (and readinessError() twice more) for one answer, so a cold Python start
     * ran twice and the whole list was built twice (code review finding 15).
     * The seam exists so a JVM test can count the questions.
     */
    internal suspend fun capabilities(
        askPython: suspend () -> Boolean,
        askForge: suspend () -> String?,
    ): List<Capability> {
        val pythonReady = askPython()
        val forgeError = askForge()
        return listOf(
            Capability("js", true, "built-in interpreter"),
            Capability(
                "python",
                pythonReady,
                if (pythonReady) "CPython in the APK" else "interpreter failed to start",
            ),
            Capability("kotlin-patch", forgeError == null, forgeError ?: "toolchain verified"),
        )
    }

    private fun pythonStarted(context: Context): Boolean = runCatching {
        if (Python.isStarted()) return@runCatching true
        Python.start(com.chaquo.python.android.AndroidPlatform(context))
        Python.isStarted()
    }.getOrDefault(false)

    /** Null when at least one engine can run — the honest gate for tools. */
    suspend fun readinessError(context: Context): String? = readinessErrorOn(capabilities(context))

    /** Built from one capability list, so the list is not built again. */
    internal fun readinessErrorOn(all: List<Capability>): String? {
        if (all.any { it.ready }) return null
        return "The app's computer has no runnable engine: " +
            all.joinToString("; ") { "${it.id} — ${it.detail}" }
    }
}
