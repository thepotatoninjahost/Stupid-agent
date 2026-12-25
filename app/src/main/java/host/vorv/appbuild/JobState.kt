package host.vorv.appbuild

/**
 * One app job as it sits on disk, between steps.
 *
 * Slice 3 makes a job a list of steps, and each step is its own model call. A
 * job that only lives in memory dies with the process, so the whole state is
 * written here after every change: the sentence, the plan, every step with its
 * status and its note, which files this job made, which files the model wrote,
 * and whether the owner already allowed it.
 *
 * The format is one record per line, tab separated, escaped, with a version
 * header. It is deliberately not JSON: this file has to be readable and
 * writable by a plain JVM program with no libraries, so a test can kill a real
 * process and read the state back in a second one. An unknown or damaged line
 * is refused whole; a half-read job would be a lie about what is done.
 */
enum class StepStatus {
    /** Not started yet, or started and lost when the process died. */
    WAITING,

    /** Started in this process. A crash leaves it here, so a resume retries it. */
    RUNNING,

    /** Finished by the model. */
    DONE,

    /**
     * An older job let app code write the file after the model failed. Kept so
     * saved jobs still decode, but it never means the work is done.
     */
    TAKEN,
}

/** One step: what it is, how far it got, and what happened. */
data class JobStep(
    val id: String,
    val title: String,
    val status: StepStatus = StepStatus.WAITING,
    val attempts: Int = 0,
    val note: String = "",
) {
    /** True only when the model finished this step. TAKEN is not done. */
    val complete: Boolean get() = status == StepStatus.DONE

    /** The card's one line for this step. Nothing here is a guess. */
    fun line(): String {
        val mark = when (status) {
            StepStatus.WAITING -> "[ ]"
            StepStatus.RUNNING -> "[>]"
            StepStatus.DONE -> "[x]"
            StepStatus.TAKEN -> "[!]"
        }
        val tail = when {
            status == StepStatus.TAKEN -> " — not done (an older job wrote it in app code): $note"
            note.isBlank() -> ""
            else -> " — $note"
        }
        return "$mark $id — $title$tail"
    }
}

/** The whole job. Immutable; [copy] is used to change one thing at a time. */
data class JobState(
    val sentence: String,
    val planJson: String = "",
    val steps: List<JobStep> = emptyList(),
    /** What the read step said each existing file does, by path. */
    val statements: Map<String, String> = emptyMap(),
    /** Files this job wrote, so a resume may change them without reading again. */
    val madeFiles: Set<String> = emptySet(),
    /** Files the model supplied, for the card's "written" line. */
    val modelFiles: Set<String> = emptySet(),
    val consentGiven: Boolean = false,
    val finished: Boolean = false,
    /** A question only the owner can answer. A job with one does not auto-resume. */
    val question: String = "",
) {
    fun step(id: String): JobStep? = steps.firstOrNull { it.id == id }

    fun withStep(step: JobStep): JobState = copy(steps = steps.map { if (it.id == step.id) step else it })

    /** The first step that still needs work, in the plan's order. */
    fun nextStep(): JobStep? = steps.firstOrNull { !it.complete }

    /** True only when there is at least one step and every one is finished. */
    fun allStepsComplete(): Boolean = steps.isNotEmpty() && nextStep() == null

    fun encode(): String = buildString {
        appendLine("JOB\t$VERSION")
        appendLine("SENTENCE\t" + escape(sentence))
        appendLine("PLAN\t" + escape(planJson))
        appendLine("CONSENT\t" + if (consentGiven) "1" else "0")
        appendLine("FINISHED\t" + if (finished) "1" else "0")
        appendLine("QUESTION\t" + escape(question))
        for ((path, what) in statements) appendLine("READ\t${escape(path)}\t${escape(what)}")
        for (path in madeFiles) appendLine("MADE\t${escape(path)}")
        for (path in modelFiles) appendLine("MODEL\t${escape(path)}")
        for (step in steps) {
            appendLine(
                "STEP\t${escape(step.id)}\t${step.status.name}\t${step.attempts}\t" +
                    "${escape(step.title)}\t${escape(step.note)}",
            )
        }
    }

    companion object {
        const val VERSION = 1

        /** The file name inside the project folder. */
        const val FILE = "job-state.txt"

        fun decode(text: String): JobState? {
            val lines = text.lines().filter { it.isNotEmpty() }
            if (lines.firstOrNull() != "JOB\t$VERSION") return null
            var sentence: String? = null
            var plan = ""
            var consent = false
            var finished = false
            var question = ""
            val statements = linkedMapOf<String, String>()
            val made = linkedSetOf<String>()
            val model = linkedSetOf<String>()
            val steps = mutableListOf<JobStep>()
            for (line in lines.drop(1)) {
                val parts = line.split('\t')
                when (parts[0]) {
                    "SENTENCE" -> sentence = escape(parts.getOrNull(1) ?: return null, true)
                    "PLAN" -> plan = escape(parts.getOrNull(1) ?: return null, true)
                    "CONSENT" -> consent = parts.getOrNull(1) == "1"
                    "FINISHED" -> finished = parts.getOrNull(1) == "1"
                    "QUESTION" -> question = escape(parts.getOrNull(1) ?: return null, true)
                    "READ" -> {
                        if (parts.size != 3) return null
                        statements[escape(parts[1], true)] = escape(parts[2], true)
                    }
                    "MADE" -> made += escape(parts.getOrNull(1) ?: return null, true)
                    "MODEL" -> model += escape(parts.getOrNull(1) ?: return null, true)
                    "STEP" -> {
                        if (parts.size != 6) return null
                        val status = StepStatus.entries.firstOrNull { it.name == parts[2] } ?: return null
                        steps += JobStep(
                            id = escape(parts[1], true),
                            title = escape(parts[4], true),
                            status = status,
                            attempts = parts[3].toIntOrNull() ?: return null,
                            note = escape(parts[5], true),
                        )
                    }
                    else -> return null
                }
            }
            return JobState(
                sentence = sentence ?: return null,
                planJson = plan,
                steps = steps,
                statements = statements,
                madeFiles = made,
                modelFiles = model,
                consentGiven = consent,
                finished = finished,
                question = question,
            )
        }

        private fun escape(value: String): String = value
            .replace("\\", "\\\\")
            .replace("\t", "\\t")
            .replace("\r", "")
            .replace("\n", "\\n")

        private fun escape(value: String, unescape: Boolean): String {
            if (!unescape) return escape(value)
            val out = StringBuilder()
            var i = 0
            while (i < value.length) {
                val c = value[i]
                if (c == '\\' && i + 1 < value.length) {
                    when (value[i + 1]) {
                        't' -> out.append('\t')
                        'n' -> out.append('\n')
                        else -> out.append(value[i + 1])
                    }
                    i += 2
                } else {
                    out.append(c)
                    i++
                }
            }
            return out.toString()
        }
    }
}
