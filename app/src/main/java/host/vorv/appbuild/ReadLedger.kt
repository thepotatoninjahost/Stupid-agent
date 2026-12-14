package host.vorv.appbuild

import java.io.File

/**
 * Read before change, enforced where the bytes are written.
 *
 * His rule: Vorv must read existing code and say what it does before it changes
 * it. A rule that lives only in a prompt is a wish. [JobWriter] refuses to
 * write a file that already exists, was not made by this job, and has no
 * statement in this ledger — and a refused write leaves the file untouched.
 *
 * Files this job made need no read: Vorv wrote them from its own steps, and the
 * state says so across a kill.
 */
class ReadLedger {

    private val statements = linkedMapOf<String, String>()

    fun read(path: String, what: String) {
        statements[path] = what
    }

    fun stated(path: String): String? = statements[path]

    fun statements(): Map<String, String> = statements.toMap()

    fun mayChange(path: String, madeInThisJob: Boolean): Boolean =
        madeInThisJob || statements.containsKey(path)

    fun line(): String =
        if (statements.isEmpty()) "new app: no earlier files" else
            "read ${statements.size} files before change: " +
                statements.entries.joinToString("; ") { (path, what) -> "$path — $what" }
}

/** Writes one project file, under the read-before-change rule. */
object JobWriter {

    sealed interface Result {
        data object Ok : Result
        data class Refused(val reason: String) : Result
    }

    fun write(
        project: File,
        path: String,
        text: String,
        ledger: ReadLedger,
        madeInThisJob: Boolean,
    ): Result {
        val target = File(project, path)
        refuse(target, path, ledger, madeInThisJob)?.let { return Result.Refused(it) }
        target.parentFile?.mkdirs()
        target.writeText(text)
        return Result.Ok
    }

    fun writeBytes(
        project: File,
        path: String,
        bytes: ByteArray,
        ledger: ReadLedger,
        madeInThisJob: Boolean,
    ): Result {
        val target = File(project, path)
        refuse(target, path, ledger, madeInThisJob)?.let { return Result.Refused(it) }
        target.parentFile?.mkdirs()
        target.writeBytes(bytes)
        return Result.Ok
    }

    /** The refusal, or null when the write may happen. */
    private fun refuse(target: File, path: String, ledger: ReadLedger, madeInThisJob: Boolean): String? {
        if (madeInThisJob) return null
        if (!target.isFile) return null
        if (ledger.stated(path) != null) return null
        return "I have not read $path, so I did not change it. Read it and say what it does first."
    }
}
