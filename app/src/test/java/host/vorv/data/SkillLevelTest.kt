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
 * A-43: `recordSuccess` raised xp but left every skill at the default level 1,
 * so the screen's "Lv" was decoration. The level is written in the same UPDATE
 * that raises xp; this test fails on the old query.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class SkillLevelTest {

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
    fun `recordSuccess stores the level its xp buys`() = runBlocking {
        val dao = db.skillDao()
        dao.upsert(Skill(name = "file_read", domain = "tools", xp = 95, level = 1))

        dao.recordSuccess("file_read")
        dao.recordSuccess("file_read")

        val row = dao.getByName("file_read")!!
        assertEquals("two successes add 10 xp", 105, row.xp)
        assertEquals("105 xp is level 2, not the default 1", 2, row.level)
    }

    @Test
    fun `a whole level and the next one keep their stored number`() = runBlocking {
        val dao = db.skillDao()
        dao.upsert(Skill(name = "shell", domain = "tools", xp = 190, level = 1))

        repeat(2) { dao.recordSuccess("shell") }

        val row = dao.getByName("shell")!!
        assertEquals(200, row.xp)
        assertEquals("exactly 200 xp is still level 3", 3, row.level)
    }
}
