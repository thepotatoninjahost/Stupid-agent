package host.vorv.kernel

import android.content.Context
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import java.io.File

/**
 * File-backed task checkpoints.
 *
 * Two slots, both private to the app:
 *
 *  - `current.json` — the task that is running NOW. Rewritten after each tool
 *    call with an atomic rename, so a crash mid-write cannot leave half a JSON
 *    document.
 *  - `interrupted.json` — the task that must be resumed. A checkpoint left in
 *    `running` by a dead process is moved here at boot (see
 *    [markBootInterrupted]).
 *
 * Plain files, not a second Room table: a checkpoint is one small document that
 * is overwritten constantly, and it must be readable before the database is
 * open. A corrupt document is reported as "no checkpoint" and left on disk for
 * inspection — it is never silently deleted.
 */
class TaskStateStore(private val dir: File) {

    constructor(context: Context) : this(File(context.filesDir, "task_state"))

    private val gson: Gson = GsonBuilder().disableHtmlEscaping().create()
    private val current = File(dir, "current.json")
    private val interrupted = File(dir, "interrupted.json")

    @Synchronized
    fun readCurrent(): TaskState? = read(current)

    @Synchronized
    fun readInterrupted(): TaskState? = read(interrupted)

    /** Writes the running task's checkpoint. Returns false if the disk refused. */
    @Synchronized
    fun checkpoint(state: TaskState, now: Long = System.currentTimeMillis()): Boolean =
        write(current, state.copy(status = TaskState.RUNNING, updatedAt = now))

    /** The user stopped the task: keep it as the resume point. */
    @Synchronized
    fun interrupt(
        state: TaskState,
        now: Long = System.currentTimeMillis(),
        lastAnswer: String? = state.lastAnswer,
        replaceExisting: Boolean = false,
    ): Boolean = archive(state, TaskState.INTERRUPTED, now, lastAnswer, replaceExisting)

    /** The attempt ended with an error: keep it as the resume point too. */
    @Synchronized
    fun fail(
        state: TaskState,
        now: Long = System.currentTimeMillis(),
        lastAnswer: String? = state.lastAnswer,
        replaceExisting: Boolean = false,
    ): Boolean = archive(state, TaskState.FAILED, now, lastAnswer, replaceExisting)

    /**
     * Writes the interrupted slot. A different unfinished task already there
     * is NOT overwritten unless this task was resuming it: one slot, first
     * unfinished task wins, and an unrelated failure cannot erase it.
     */
    private fun archive(
        state: TaskState,
        status: String,
        now: Long,
        lastAnswer: String?,
        replaceExisting: Boolean,
    ): Boolean {
        val existing = read(interrupted)
        if (!replaceExisting && existing != null && existing.taskId != state.taskId) {
            current.delete()
            return false
        }
        val kept = write(
            interrupted,
            state.copy(status = status, updatedAt = now, lastAnswer = lastAnswer),
        )
        current.delete()
        return kept
    }

    /**
     * A `running` checkpoint on disk at startup belongs to a process that is
     * gone. Moves it to the interrupted slot and reports it, or null when
     * there is nothing to resume.
     */
    @Synchronized
    fun markBootInterrupted(now: Long = System.currentTimeMillis()): TaskState? {
        val state = read(current) ?: return null
        if (state.status != TaskState.RUNNING) {
            current.delete()
            return null
        }
        val existing = read(interrupted)
        if (existing != null && existing.taskId != state.taskId) {
            current.delete()
            return existing
        }
        val moved = write(
            interrupted,
            state.copy(status = TaskState.INTERRUPTED, updatedAt = now),
        )
        if (!moved) return null
        current.delete()
        return read(interrupted)
    }

    /** The task finished successfully: its running checkpoint is retired. */
    @Synchronized
    fun clearCurrent() {
        current.delete()
    }

    /** The interrupted task was resumed and finished: nothing is left. */
    @Synchronized
    fun clear() {
        current.delete()
        interrupted.delete()
    }

    private fun read(file: File): TaskState? {
        if (!file.isFile) return null
        return try {
            gson.fromJson(file.readText(), TaskState::class.java)
        } catch (e: Exception) {
            null
        }
    }

    private fun write(file: File, state: TaskState): Boolean {
        return try {
            dir.mkdirs()
            val tmp = File(dir, file.name + ".tmp")
            tmp.writeText(gson.toJson(state))
            if (tmp.renameTo(file)) {
                true
            } else {
                // Same-directory rename is atomic; this fallback only runs on a
                // filesystem that refused it.
                file.delete()
                tmp.renameTo(file)
            }
        } catch (e: Exception) {
            false
        }
    }
}
