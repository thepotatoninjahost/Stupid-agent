package host.vorv.appbuild

import host.vorv.ChatMessage
import host.vorv.data.dao.TaskDao
import host.vorv.data.entity.AgentTask
import java.io.File

/**
 * Order 9: the old card and task row must tell the truth after a resume.
 *
 * Before this, a resumed job inserted a second task row and a second chat
 * message; the older row stayed failed and the older card stayed at
 * "Built: not yet" even when the saved job was FINISHED and the app worked.
 * These small helpers find that exact old card and row so the resume updates
 * them in place, and a finished saved job can repair stale rows at boot.
 */
object AppResumeReconcile {

    const val APP_CARD_START = "App build"

    /** True only for an app-build card that still says nothing was built or tested. */
    fun isStaleCard(content: String): Boolean {
        val text = content.trimStart()
        if (!text.startsWith(APP_CARD_START)) return false
        return text.contains("Built: not yet") || text.contains("Tested: not yet")
    }

    /**
     * Every stale app card that follows a user message with the same sentence.
     * A later resend starts a new user segment, so the older segment is found
     * on purpose: that is the card that must be corrected.
     */
    fun staleCardsFor(messages: List<ChatMessage>, sentence: String): List<ChatMessage> {
        val wanted = sentence.trim()
        val out = linkedMapOf<String, ChatMessage>()
        for ((index, message) in messages.withIndex()) {
            if (message.role != "user" || message.content.trim() != wanted) continue
            var at = index + 1
            while (at < messages.size && messages[at].role != "user") {
                val candidate = messages[at]
                if (candidate.role == "assistant" && isStaleCard(candidate.content)) {
                    out[candidate.id] = candidate
                }
                at++
            }
        }
        return out.values.toList()
    }

    /** Reuse the earlier failed row for the same request, or insert a new one. */
    suspend fun taskForStart(
        taskDao: TaskDao,
        sentence: String,
        resuming: Boolean,
    ): AgentTask {
        if (resuming) {
            val old = taskDao.latestReopenableForPrompt(sentence)
            if (old != null) {
                taskDao.reopen(old.id)
                return old.copy(status = "in_progress", summary = null, error = null, completedAt = null)
            }
        }
        val task = AgentTask(
            prompt = sentence,
            status = "in_progress",
            startedAt = System.currentTimeMillis(),
        )
        taskDao.insert(task)
        return task
    }

    /** What a finished saved job really did, in the five card lines. */
    fun finishedSummary(project: File, state: JobState): String? {
        if (!state.finished) return null
        val plan = (AppPlan.parse(state.planJson) as? AppPlan.Result.Ok)?.plan ?: return null
        val tested = state.step("test")?.note.orEmpty()
        if (tested.isBlank()) return null
        val apk = File(project, "app.apk").takeIf { it.isFile } ?: return null
        val card = AppBuildCard(
            read = state.step("read")?.note.orEmpty(),
            plan = "${plan.name}: ${plan.screens.joinToString(" / ") { it.title }}, " +
                "${plan.files.size} file(s), ${plan.screens.size} screen(s)",
            wrote = AppBuildCard.wroteLine(state.modelFiles.count { it in plan.files }, plan.files.size),
            built = AppBuildCard.builtLine(apk.length(), host.vorv.forge.sha256(apk)),
            tested = tested,
            note = "updated from the saved finished job ${project.name}",
            steps = state.steps,
        )
        return card.summary()
    }
}
