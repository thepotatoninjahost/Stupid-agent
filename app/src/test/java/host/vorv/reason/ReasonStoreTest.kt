package host.vorv.reason

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import host.vorv.data.VorvDatabase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Room belief/evidence storage and procedure storage survive a reopen. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class ReasonStoreTest {
    private lateinit var context: Context
    private lateinit var db: VorvDatabase
    private val dbName = "reason-store-test.db"

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase(dbName)
        db = open()
    }

    @After
    fun tearDown() {
        db.close()
        context.deleteDatabase(dbName)
    }

    private fun open(): VorvDatabase = Room.databaseBuilder(context, VorvDatabase::class.java, dbName)
        .allowMainThreadQueries()
        .addMigrations(*VorvDatabase.ALL_MIGRATIONS)
        .build()

    @Test
    fun `beliefs and evidence survive a database reopen`() {
        val store = RoomBeliefStore(db)
        val core = ReasoningCore(store = store)
        core.ingestUserMessage("The spare key is in the red drawer.", now = 1_000L)
        core.ingestUserMessage("No, the spare key moved to the blue box.", now = 2_000L)
        val before = core.query("Where is the spare key?", now = 2_100L)
        assertEquals("blue box", (before as InferenceResult.Proven).term.objectValue)
        val oldKey = Term.of("spare key", "located-in", "red drawer").key
        val old = store.get(oldKey)
        assertNotNull("old evidence stays in Room", old)
        assertEquals(2, old!!.evidence.size)
        assertTrue("old belief remains visible as contradicted", old.truth.isContradictory)

        db.close()
        db = open()
        val reopened = ReasoningCore(store = RoomBeliefStore(db))
        val after = reopened.query("Where is the spare key?", now = 3_000L)
        assertTrue(after.toString(), after is InferenceResult.Proven)
        assertEquals("blue box", (after as InferenceResult.Proven).term.objectValue)
        val rows = db.reasonDao().allEvidence()
        assertEquals("both correction evidence rows persisted", 3, rows.size)
    }

    @Test
    fun `retraction recomputes truth and empty belief becomes unknown after reopen`() {
        val store = RoomBeliefStore(db)
        val core = ReasoningCore(store = store)
        core.ingestUserMessage("The badge is in the locker.", now = 1_000L)
        val term = Term.of("badge", "located-in", "locker")
        val evidenceId = store.get(term.key)!!.evidence.single().id
        core.retract(term, evidenceId, now = 2_000L)

        assertTrue(core.query("Where is the badge?", now = 2_500L) is InferenceResult.Unknown)
        db.close()
        db = open()
        val reopened = ReasoningCore(store = RoomBeliefStore(db))
        assertTrue(reopened.query("Where is the badge?", now = 3_000L) is InferenceResult.Unknown)
        val row = db.reasonDao().belief(term.key)
        assertNotNull("retracted belief is kept, not deleted", row)
        assertEquals(0, db.reasonDao().evidenceFor(term.key).count { it.retractedAt == null })
    }

    @Test
    fun `procedures and uses persist in Room across reopen`() {
        val library = SkillLibrary(RoomProcedureStore(db))
        library.recordToolStep("task-1", "file_read", """{"path":"a"}""", true, "fp")
        val promoted = library.completeTask("task-1", "Read file a", taskOk = true)
        assertNotNull(promoted)
        library.recordUse(promoted!!, "task-2", ok = true, reason = "reused")

        db.close()
        db = open()
        val reopened = SkillLibrary(RoomProcedureStore(db))
        val stored = reopened.all().single()
        assertEquals("normalized task label", "read file a", stored.name)
        assertEquals("task-1", stored.verifiedTaskId)
        assertEquals(listOf("file_read"), stored.steps.map { it.tool })
        val uses = reopened.usesFor(stored.id)
        assertEquals(1, uses.size)
        assertEquals("task-2", uses.single().taskId)
        assertTrue(uses.single().ok)
    }
}
