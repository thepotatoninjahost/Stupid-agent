package host.vorv.data

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Step 6's table, tested against the real migration the Room builder uses.
 * The point of the test is what must NOT happen: existing chat history being
 * lost, and a repeated fact being stored twice.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class LearningMigrationTest {

    private val v4ChatDdl = """
        CREATE TABLE IF NOT EXISTS `chat_messages` (
            `rowId` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
            `id` TEXT NOT NULL,
            `ts` INTEGER NOT NULL,
            `role` TEXT NOT NULL,
            `content` TEXT NOT NULL,
            `citationsJson` TEXT NOT NULL
        )
    """.trimIndent()

    private fun openV4Db(context: Context, name: String): SupportSQLiteDatabase {
        val config = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(name)
            .callback(object : SupportSQLiteOpenHelper.Callback(4) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL(v4ChatDdl)
                }
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
            })
            .build()
        return FrameworkSQLiteOpenHelperFactory().create(config).writableDatabase
    }

    @Test
    fun `migration 4_5 creates the ledger and keeps chat history`() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<Context>()
        val db = openV4Db(context, "migration-4-5.db")
        try {
            db.execSQL(
                "INSERT INTO chat_messages (id, ts, role, content, citationsJson) " +
                    "VALUES ('m-1', 1000, 'user', 'hello', '[]')",
            )

            VorvDatabase.MIGRATION_4_5.migrate(db)

            val cols = mutableListOf<String>()
            db.query("PRAGMA table_info(learning_rows)").use { c ->
                while (c.moveToNext()) cols.add(c.getString(1))
            }
            assertEquals(
                listOf(
                    "id", "ts", "kind", "sessionId", "inputText", "outputText", "toolCsv",
                    "ok", "errorClass", "engineLabel", "sourceUrl", "quote", "weight",
                    "dedupeKey", "split", "tokenCount",
                ),
                cols,
            )

            // A-109: names alone are not the schema Room validates. Pin the
            // declared types, nullability and primary-key position too.
            val details = mutableMapOf<String, Triple<String, Int, Int>>()
            db.query("PRAGMA table_info(learning_rows)").use { c ->
                while (c.moveToNext()) {
                    details[c.getString(1)] = Triple(c.getString(2), c.getInt(3), c.getInt(5))
                }
            }
            assertEquals(Triple("INTEGER", 1, 1), details["id"])
            assertEquals(Triple("INTEGER", 1, 0), details["ts"])
            assertEquals(Triple("TEXT", 1, 0), details["kind"])
            assertEquals(Triple("TEXT", 1, 0), details["inputText"])
            assertEquals("ok is nullable in the entity", Triple("INTEGER", 0, 0), details["ok"])
            assertEquals(Triple("REAL", 1, 0), details["weight"])
            assertEquals(Triple("TEXT", 1, 0), details["dedupeKey"])

            data class IndexRow(val unique: Boolean, val column: String)
            fun index(name: String): IndexRow {
                var unique = false
                db.query("PRAGMA index_list(learning_rows)").use { c ->
                    while (c.moveToNext()) {
                        if (c.getString(1) == name) unique = c.getInt(2) != 0
                    }
                }
                val columns = mutableListOf<String>()
                db.query("PRAGMA index_info($name)").use { c ->
                    while (c.moveToNext()) columns.add(c.getString(2))
                }
                assertEquals("$name must be single-column", 1, columns.size)
                return IndexRow(unique, columns.single())
            }
            val idx = mutableListOf<String>()
            db.query("PRAGMA index_list(learning_rows)").use { c ->
                while (c.moveToNext()) idx.add(c.getString(1))
            }
            assertTrue(idx.contains("index_learning_rows_dedupeKey"))
            assertTrue(idx.contains("index_learning_rows_ts"))
            assertTrue(idx.contains("index_learning_rows_kind"))
            assertEquals(IndexRow(true, "dedupeKey"), index("index_learning_rows_dedupeKey"))
            assertEquals(IndexRow(false, "ts"), index("index_learning_rows_ts"))
            assertEquals(IndexRow(false, "kind"), index("index_learning_rows_kind"))

            // Chat history is untouched by the upgrade.
            db.query("SELECT content FROM chat_messages WHERE id = 'm-1'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("hello", c.getString(0))
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun `the same fact cannot be stored twice`() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<Context>()
        val db = openV4Db(context, "migration-4-5-unique.db")
        try {
            VorvDatabase.MIGRATION_4_5.migrate(db)
            val insert = { key: String ->
                db.execSQL(
                    "INSERT INTO learning_rows (ts, kind, sessionId, inputText, outputText, toolCsv, " +
                        "engineLabel, weight, dedupeKey, split, tokenCount) " +
                        "VALUES (1, 'CHAT_ASSISTANT', '', 'q', 'a', '', '', 0.6, '$key', 'TRAIN', 0)",
                )
            }
            insert("same-key")
            try {
                insert("same-key")
                fail("a duplicate dedupeKey must be refused by the UNIQUE index")
            } catch (expected: android.database.sqlite.SQLiteConstraintException) {
                // The index did its job.
            }
        } finally {
            db.close()
        }
    }

    /**
     * #212: the UNIQUE index proves raw SQL is refused, not that the app's own
     * write path handles a repeat. `LearningStore.record` must strengthen the
     * existing row instead of throwing or adding a second copy.
     */
    @Test
    fun `the app path records a repeated fact once`() = kotlinx.coroutines.runBlocking {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<Context>()
        val db = androidx.room.Room.inMemoryDatabaseBuilder(context, VorvDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val store = host.vorv.learn.LearningStore(db.learningDao())
            val row = host.vorv.learn.LearningLedger.Row(
                ts = 1_700_000_000_000,
                kind = host.vorv.learn.LearningLedger.Kind.CHAT_ASSISTANT,
                sessionId = "s1",
                inputText = "the same question",
                outputText = "the same answer",
            )
            store.record(row)
            store.record(row)
            assertEquals("a repeated fact is one row, not two", 1, db.learningDao().all().size)
        } finally {
            db.close()
        }
    }

    @Test
    fun `the database ships the ledger migration`() {
        assertTrue(VorvDatabase.ALL_MIGRATIONS.contains(VorvDatabase.MIGRATION_4_5))
        // A-110: membership of one object says nothing about the path. The
        // database is at version 11, so all ten steps must be present.
        // One entry per version step: 1→2 … 10→11. The import queue (10→11)
        // is the newest, and forgetting it here would wipe a step silently.
        assertEquals(10, VorvDatabase.ALL_MIGRATIONS.size)
        assertTrue(VorvDatabase.ALL_MIGRATIONS.contains(VorvDatabase.MIGRATION_5_6))
        assertTrue(VorvDatabase.ALL_MIGRATIONS.contains(VorvDatabase.MIGRATION_6_7))
        assertTrue(VorvDatabase.ALL_MIGRATIONS.contains(VorvDatabase.MIGRATION_7_8))
        assertTrue(VorvDatabase.ALL_MIGRATIONS.contains(VorvDatabase.MIGRATION_8_9))
        assertTrue(VorvDatabase.ALL_MIGRATIONS.contains(VorvDatabase.MIGRATION_9_10))
        assertTrue(VorvDatabase.ALL_MIGRATIONS.contains(VorvDatabase.MIGRATION_10_11))
    }
}
