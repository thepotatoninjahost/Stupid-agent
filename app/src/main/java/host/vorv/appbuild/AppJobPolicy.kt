package host.vorv.appbuild

/**
 * The stop rules of one build job, kept pure so they are testable.
 *
 * The owner's rule: an accepted plan may take as many rounds as it needs, so
 * there is no time wall. What there IS, is a stuck-breaker: the same file
 * rewritten three times, or six builds, means the job is not progressing. It
 * then stops and asks him, in one sentence — it does not spin, and it does not
 * quietly give up.
 */
object AppJobPolicy {

    const val MAX_REWRITES_PER_FILE = 3
    const val MAX_BUILDS = 6
    const val MAX_PLAN_RETRIES = 1

    sealed interface Next {
        /** The build passed; install and test it. */
        data object Test : Next

        /** Rewrite [file] (attempt [attempt], 1-based for this file). */
        data class Repair(val file: String, val attempt: Int) : Next

        /** Stop asking the model: app code writes a known-good [file] and the build runs again. */
        data class TakeOver(val file: String) : Next

        /** Stop and ask the owner exactly this one question. */
        data class AskOwner(val question: String) : Next
    }

    fun afterBuild(
        ok: Boolean,
        builds: Int,
        failingFile: String?,
        rewritesForFile: Int,
        takenOver: Boolean = false,
    ): Next {
        if (ok) return Next.Test
        if (builds >= MAX_BUILDS) {
            return Next.AskOwner(
                "The app still does not build after $MAX_BUILDS builds. " +
                    "I stopped. Shall I keep the last error and try one more build, or leave it here?",
            )
        }
        if (failingFile == null) {
            return Next.AskOwner(
                "The build failed but the compiler did not name a file I wrote, so I have nothing safe to fix. " +
                    "I stopped. Shall I show you the compiler's last lines?",
            )
        }
        if (rewritesForFile >= MAX_REWRITES_PER_FILE) {
            // His rule: do not stop with a refusal, try a different way. App code
            // writes a known-good version of that one file and the build runs
            // again. Only if that fails too is there a question for him.
            if (!takenOver) return Next.TakeOver(failingFile)
            return Next.AskOwner(
                "I rewrote $failingFile $MAX_REWRITES_PER_FILE times, then wrote it myself, and it " +
                    "still does not compile. I stopped. Shall I leave that screen out of the app?",
            )
        }
        return Next.Repair(failingFile, rewritesForFile + 1)
    }

    /** True only while a plan may be asked for again. */
    fun mayRetryPlan(attempt: Int): Boolean = attempt <= MAX_PLAN_RETRIES
}
