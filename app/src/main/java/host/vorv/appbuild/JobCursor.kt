package host.vorv.appbuild

import java.io.File

/**
 * Walks a job's steps and saves after every change.
 *
 * The cursor is the only thing that decides what runs next. [next] returns the
 * first step that is not finished, so a resumed job cannot re-run a step that
 * was done before the process died. Every change goes to disk before the caller
 * gets control again: a step marked done on the card is a step marked done in
 * the file, or [saveError] is set and the job stops.
 */
class JobCursor(
    private val project: File,
    initial: JobState,
    private val onState: (JobState) -> Unit = {},
) {
    var state: JobState = initial
        private set

    /** Set when the state could not be saved; the job must stop then. */
    var saveError: String? = null
        private set

    init {
        // The job exists from its first step: a kill before that has nothing to
        // resume, which is honest, but a kill after it must find the plan.
        persist(initial)
    }

    fun next(): JobStep? = state.nextStep()

    fun start(step: JobStep): JobStep {
        val current = state.step(step.id) ?: step
        val next = current.copy(
            status = StepStatus.RUNNING,
            attempts = current.attempts + 1,
            note = "",
        )
        commit(state.withStep(next))
        return next
    }

    /** Change the note of a running step; it is still unfinished. */
    fun note(step: JobStep, note: String) {
        val current = state.step(step.id) ?: return
        commit(state.withStep(current.copy(note = note)))
    }

    fun finish(step: JobStep, note: String) {
        val current = state.step(step.id) ?: return
        commit(state.withStep(current.copy(status = StepStatus.DONE, note = note)))
    }

    fun takeOver(step: JobStep, note: String) {
        val current = state.step(step.id) ?: return
        commit(state.withStep(current.copy(status = StepStatus.TAKEN, note = note)))
    }

    /** Back to waiting, with the reason: a later run retries this step. */
    fun park(step: JobStep, note: String) {
        val current = state.step(step.id) ?: return
        commit(state.withStep(current.copy(status = StepStatus.WAITING, note = note)))
    }

    fun made(path: String) {
        if (path in state.madeFiles) return
        commit(state.copy(madeFiles = state.madeFiles + path))
    }

    fun model(path: String) {
        if (path in state.modelFiles) return
        commit(state.copy(modelFiles = state.modelFiles + path))
    }

    fun readStatements(statements: Map<String, String>) {
        if (statements.isEmpty()) return
        commit(state.copy(statements = state.statements + statements))
    }

    fun consent() {
        commit(state.copy(consentGiven = true))
    }

    /** The job is waiting on a decision only the owner can make. */
    fun ask(question: String) {
        commit(state.copy(question = question))
    }

    /** The owner sent the sentence again: the question is being answered. */
    fun answerQuestion() {
        if (state.question.isBlank()) return
        commit(state.copy(question = ""))
    }

    fun finishJob() {
        commit(state.copy(finished = true, question = ""))
    }

    private fun commit(next: JobState) {
        persist(next)
        onState(next)
    }

    private fun persist(next: JobState) {
        state = next
        if (!JobStore.save(project, next)) {
            saveError = "I could not save the job to ${JobStore.file(project).absolutePath}, " +
                "so a kill would lose it. I stopped rather than pretend it is safe."
        }
    }
}
