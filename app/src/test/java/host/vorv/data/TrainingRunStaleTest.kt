package host.vorv.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import host.vorv.data.entity.TrainingRunEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A-40: `failStale` is meant for runs a dead process left behind. Its UPDATE
 * had no age predicate, so the training worker that had just inserted its own
 * "running" row at the same `startedAt` marked itself failed at the moment it
 * started. The age predicate is the fix, and this test is the evidence.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class TrainingRunStaleTest {

    private lateinit var db: VorvDatabase

    @Before fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, VorvDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After fun tearDown() {
        db.close()
    }

    @Test
    fun `failStale leaves a run that started at the same instant`() = runBlocking {
        val dao = db.trainingRunDao()
        val old = dao.insert(
            TrainingRunEntity(
                startedAt = 100L, state = "running", rung = "", corpusRows = 0,
                message = "left by a dead process",
            )
        )
        val fresh = dao.insert(
            TrainingRunEntity(
                startedAt = 200L, state = "running", rung = "", corpusRows = 0,
                message = "this process's run",
            )
        )

        dao.failStale(now = 200L, why = "the process was killed")

        val rows = dao.recent()
        assertEquals("the dead run is failed", "failed", rows.first { it.id == old }.state)
        assertEquals("the live run is still running", "running", rows.first { it.id == fresh }.state)
    }
}
