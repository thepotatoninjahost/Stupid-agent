package host.vorv.appbuild

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import host.vorv.data.VorvDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Order 11: every finished app job leaves a real lesson in memory and in the
 * knowledge web, and the next job recalls it. No invented text: the note is
 * built only from the job's plan, its recorded failures, its repairs and its
 * phone-test result.
 *
 * Fails on the old code: JobLessons did not exist and app jobs wrote no memory.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class JobLessonsTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private lateinit var db: VorvDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, VorvDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun stateWithRepair() = JobState(
        sentence = "build me a workout tracker",
        steps = listOf(
            JobStep("plan", "plan", StepStatus.DONE, 1, "Workout Tracker: Workouts / Exercises"),
            JobStep("file:res/layout/activity_home.xml", "layout", StepStatus.DONE, 1, "written"),
            JobStep(
                "build", "build", StepStatus.DONE, 1,
                "built in 3 build(s); host.vorv.app.workout_tracker",
            ),
            JobStep(
                "file:Main.kt", "main", StepStatus.WAITING, 2,
                "repairing Main.kt (try 1 of 3): unresolved reference show",
            ),
        ),
    )

    private fun card() = AppBuildCard(
        plan = "Workout Tracker: Workouts / Exercises / Log Session, 9 file(s), 8 screen(s)",
        built = "app.apk, 702171 bytes, sha256 abc123…",
        tested = "12 of 12 steps passed on host.vorv.app.workout_tracker · checked in one run",
        note = "model moved to the next door because nvidia refused",
    )

    @Test
    fun `a job lesson is saved in memory and the web and recalled by a later job`() = runBlocking {
        val record = JobLessons.record("build me a workout tracker", "workout_tracker", stateWithRepair(), card())
        val content = record.content()
        assertTrue("the plan must be in the lesson", content.contains("Workout Tracker"))
        assertTrue("the real repair must be in the lesson", content.contains("repairing Main.kt"))
        assertTrue("the real outcome must be in the lesson", content.contains("passed the phone test"))
        assertFalse("no made-up money text", content.contains("money", ignoreCase = true))

        val id = JobLessons.remember(db, record, now = 1_000L)
        val row = db.knowledgeDao().getActive(id)
        assertTrue("the flat memory row must exist", row != null)
        assertEquals(JobLessons.SOURCE, row!!.source)
        assertTrue("the web must hold the lesson node", db.knowledgeGraphDao().recentNodes(50).any { it.id == id })

        val recalled = JobLessons.recall(db, meaning = null, meaningEnabled = false, sentence = "make a workout app", limit = 4)
        assertEquals(1, recalled.size)
        assertTrue("the next job must get the earlier lesson", recalled.single().contains("Workout Tracker"))
        val section = JobLessons.promptSection(recalled)
        assertTrue(section.contains("What earlier app jobs taught"))
        assertTrue(section.contains("repairing Main.kt"))
    }

    @Test
    fun `a newer lesson for the same app supersedes the older one`() = runBlocking {
        val first = JobLessons.record("build me a workout tracker", "workout_tracker", stateWithRepair(), card().copy(tested = ""))
        val id1 = JobLessons.remember(db, first, now = 1_000L)
        val second = first.copy(outcome = "passed the phone test", tested = "9 of 9 steps passed")
        val id2 = JobLessons.remember(db, second, now = 2_000L)
        val active = db.knowledgeDao().activeRecent(50).filter { it.source == JobLessons.SOURCE }
        assertEquals("only the newest lesson is active", 1, active.size)
        assertEquals(id2, active.single().id)
        assertEquals("the old row is kept but superseded", id1, active.single().supersedesId)
        assertTrue(JobLessons.recall(db, null, false, "workout tracker").single().contains("passed the phone test"))
    }
}
