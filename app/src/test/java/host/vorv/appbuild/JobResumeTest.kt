package host.vorv.appbuild

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * The state and the cursor, with no phone and no model.
 *
 * What this proves: every field of a job survives a save and a load; a save
 * replaces the old state and leaves no temp file behind; the cursor returns the
 * first unfinished step and saves before it returns; a TAKEN step from an
 * older job is not finished and is offered again; and only unfinished jobs are
 * offered for resume.
 *
 * Not proved here: a real process death. `JobProcessKillTest` runs that.
 */
class JobResumeTest {

    private fun work(): File = Files.createTempDirectory("job-resume").toFile()

    private fun state(steps: List<JobStep>) = JobState(
        sentence = "make me a notes app\nwith a tab\tand a backslash \\",
        planJson = "{\"name\":\"Notes\"," + "\n" + "\"slug\":\"notes\"}",
        steps = steps,
        statements = mapOf("Main.kt" to "the launcher activity"),
        madeFiles = setOf("Main.kt", "res/values/strings.xml"),
        modelFiles = setOf("Screens.kt"),
        consentGiven = true,
    )

    @Test
    fun `every field of a job survives a save and a load`() {
        val project = work()
        val job = state(
            listOf(
                JobStep("plan", "plan the app", StepStatus.DONE, 1, "Notes, 8 screens"),
                JobStep("screen:home", "screen home", StepStatus.TAKEN, 2, "the model missed id list"),
                JobStep("build", "build the APK", StepStatus.WAITING),
            ),
        )
        assertTrue("the state was not saved", JobStore.save(project, job))
        val loaded = JobStore.load(project)
        assertEquals("the job did not come back whole", job, loaded)
        assertTrue("the state file is not in the project", JobStore.file(project).isFile)
    }

    @Test
    fun `a second save replaces the first and leaves no temp file`() {
        val project = work()
        assertTrue(JobStore.save(project, state(listOf(JobStep("a", "one")))))
        val second = state(listOf(JobStep("a", "one", StepStatus.DONE, 1, "done")))
        assertTrue(JobStore.save(project, second))
        assertEquals(second, JobStore.load(project))
        val leftovers = (project.listFiles() ?: emptyArray()).map { it.name }.filter { it != JobState.FILE }
        assertEquals("a save left files behind: $leftovers", emptyList<String>(), leftovers)
    }

    @Test
    fun `a damaged state is refused whole, not half read`() {
        val project = work()
        val good = state(listOf(JobStep("a", "one")))
        JobStore.file(project).writeText(good.encode().replace("STEP", "STEPX"))
        assertNull("a damaged state must not load", JobStore.load(project))
    }

    @Test
    fun `the cursor returns the first unfinished step, TAKEN included, and saves before it returns`() {
        val project = work()
        val steps = listOf(
            JobStep("s1", "one", StepStatus.DONE, 1, "done"),
            JobStep("s2", "two", StepStatus.TAKEN, 2, "app code"),
            JobStep("s3", "three"),
            JobStep("s4", "four"),
        )
        val cursor = JobCursor(project, state(steps))
        assertEquals("s2", cursor.next()?.id)

        val open = cursor.start(requireNotNull(cursor.next()))
        assertEquals(StepStatus.RUNNING, open.status)
        assertEquals(3, open.attempts)

        cursor.finish(open, "wrote two")
        val onDisk = requireNotNull(JobStore.load(project)) { "the cursor saved nothing" }
        assertEquals(StepStatus.DONE, onDisk.step("s2")?.status)
        assertEquals("wrote two", onDisk.step("s2")?.note)
        assertEquals("s3", cursor.next()?.id)
    }

    @Test
    fun `a taken step is not finished until the model does it and then the job completes`() {
        val project = work()
        val cursor = JobCursor(
            project,
            state(listOf(JobStep("s1", "one", StepStatus.DONE), JobStep("s2", "two", StepStatus.TAKEN))),
        )
        val step = requireNotNull(cursor.next())
        assertEquals("s2", step.id)
        assertFalse("a TAKEN step is not complete", step.complete)
        val open = cursor.start(step)
        cursor.finish(open, "written by the model")
        assertNull("a finished step must not run again", cursor.next())
        cursor.finishJob()
        assertTrue(requireNotNull(JobStore.load(project)).finished)
    }

    @Test
    fun `only unfinished jobs are offered for resume`() {
        val root = work()
        val done = File(root, "done_app").apply { mkdirs() }
        val running = File(root, "running_app").apply { mkdirs() }
        JobStore.save(done, state(listOf(JobStep("a", "one", StepStatus.DONE))).copy(finished = true))
        JobStore.save(running, state(listOf(JobStep("a", "one", StepStatus.DONE), JobStep("b", "two"))))

        val found = JobStore.unfinished(root)
        assertEquals(1, found.size)
        assertEquals("running_app", found.single().first.name)
        assertFalse(found.single().second.finished)
    }
}
