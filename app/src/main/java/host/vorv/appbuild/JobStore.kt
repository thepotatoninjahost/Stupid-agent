package host.vorv.appbuild

import java.io.File

/**
 * Reads and writes a job's state in its project folder.
 *
 * A save writes the new state to `<name>.new` and renames it over the old file.
 * `rename(2)` replaces an existing name atomically on the same filesystem —
 * "If newpath already exists, it will be atomically replaced" (man7.org,
 * rename(2)) — so a process that dies mid-write leaves the last good state,
 * never half of one. If the rename is refused the text is written directly,
 * because a job with no state on disk cannot resume and a stale state is worse
 * than a fresh one.
 *
 * What is NOT promised: the rename is not fsynced, so a power loss can still
 * lose the last step. This file survives a killed process, which is what the
 * owner's rule asks for; it is not a write-ahead log for a dead battery.
 *
 * Nothing here throws at the job: a failed save is reported to the caller, and
 * the job stops and says so instead of pretending a kill is survivable.
 */
object JobStore {

    const val FILE = JobState.FILE

    fun file(project: File): File = File(project, FILE)

    /** True when the state is on disk after this call. */
    fun save(project: File, state: JobState): Boolean = try {
        project.mkdirs()
        val text = state.encode()
        val target = file(project)
        val temp = File(project, FILE + ".new")
        temp.writeText(text)
        if (temp.renameTo(target)) {
            true
        } else {
            target.writeText(text)
            temp.delete()
            true
        }
    } catch (e: Exception) {
        false
    }

    /** The saved state, or null when there is none or it cannot be trusted. */
    fun load(project: File): JobState? {
        val target = file(project)
        if (!target.isFile) return null
        return try {
            JobState.decode(target.readText())
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Every project folder with a job that is not finished, including one that
     * stopped to ask the owner a question. A resend of the same sentence is the
     * owner answering that question, so AppJob looks here and resumes the
     * saved plan; boot auto-resume still uses [unfinished] so a waiting job
     * never starts by itself.
     */
    fun allUnfinished(projectsRoot: File): List<Pair<File, JobState>> =
        (projectsRoot.listFiles() ?: emptyArray())
            .filter { it.isDirectory }
            .mapNotNull { dir ->
                val state = load(dir) ?: return@mapNotNull null
                if (state.finished) null else dir to state
            }
            .sortedByDescending { it.first.lastModified() }

    /**
     * Every project folder with a job that is not finished and is not waiting
     * on a question from the owner. A job that stopped to ask must not restart
     * by itself on the next app start: that would be a loop, not a resume.
     */
    fun unfinished(projectsRoot: File): List<Pair<File, JobState>> =
        (projectsRoot.listFiles() ?: emptyArray())
            .filter { it.isDirectory }
            .mapNotNull { dir ->
                val state = load(dir) ?: return@mapNotNull null
                if (state.finished || state.question.isNotBlank()) null else dir to state
            }
            .sortedByDescending { it.first.lastModified() }
}
