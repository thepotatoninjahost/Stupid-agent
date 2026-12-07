package host.vorv.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import host.vorv.data.entity.Skill
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A-43: rows written before the level had a writer still say Lv 1. The boot
 * repair recomputes only the stale rows; this test is new API, so it cannot be
 * compiled against the old tree.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class SkillLevelRepairTest {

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
    fun `the boot repair fixes stale levels and leaves current ones alone`() = runBlocking {
        val dao = db.skillDao()
        dao.upsert(Skill(name = "stale", domain = "tools", xp = 250, level = 1))
        dao.upsert(Skill(name = "current", domain = "tools", xp = 120, level = 2))

        val changed = dao.repairLevels()

        assertEquals("only the stale row is rewritten", 1, changed)
        assertEquals(3, dao.getByName("stale")!!.level)
        assertEquals(2, dao.getByName("current")!!.level)
        assertEquals("a second boot has nothing to repair", 0, dao.repairLevels())
    }
}
