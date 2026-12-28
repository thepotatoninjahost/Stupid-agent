package host.vorv.data

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Migration 10 -> 11 adds the flat-memory import queue.
 *
 * The queue is what stops an old stored fact from being unreachable: every
 * row the flat memory holds gets a ledger row, so the bridge can drain them
 * all, in bounded batches, and keep going across restarts.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class FlatImportMigrationTest {

    private val v10KnowledgeDdl = """
        CREATE TABLE IF NOT EXISTS `knowledge` (
            `id` TEXT NOT NULL,
            `ts` INTEGER NOT NULL,
            `topic` TEXT NOT NULL,
            `content` TEXT NOT NULL,
            `source` TEXT NOT NULL,
            `citationType` TEXT NOT NULL,
            `citationRef` TEXT NOT NULL,
            `confidence` REAL NOT NULL,
            `timesRecalled` INTEGER NOT NULL,
            `lastRecalledAt` INTEGER,
            `supersedesId` TEXT,
            `forgottenAt` INTEGER,
            PRIMARY KEY(`id`)
        )
    """.trimIndent()

    private val v10EvidenceDdl = """
        CREATE TABLE IF NOT EXISTS `evidence` (
            `id` TEXT NOT NULL,
            `beliefKey` TEXT NOT NULL,
            `source` TEXT NOT NULL,
            `weight` REAL NOT NULL,
            `negated` INTEGER NOT NULL,
            `taskId` TEXT,
            `citationType` TEXT NOT NULL,
            `citationRef` TEXT,
            `at` INTEGER NOT NULL,
            `retractedAt` INTEGER,
            PRIMARY KEY(`id`)
        )
    """.trimIndent()

    private fun openV10(context: Context, name: String): SupportSQLiteDatabase {
        val config = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(name)
            .callback(object : SupportSQLiteOpenHelper.Callback(10) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL(v10KnowledgeDdl)
                    db.execSQL(v10EvidenceDdl)
                }

                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
            })
            .build()
        return FrameworkSQLiteOpenHelperFactory().create(config).writableDatabase
    }

    @Test
    fun `migration 10_11 creates the queue, the triggers and queues the stored rows`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = openV10(context, "flat-import-migration-10-11.db")
        try {
            db.execSQL(
                """INSERT INTO knowledge (id, ts, topic, content, source, citationType, citationRef,
                   confidence, timesRecalled, lastRecalledAt, supersedesId, forgottenAt)
                   VALUES ('keep-1', 123, 'topic', 'The key is in the chest.', 'memory_write', 'memory',
                   'keep-1', 0.9, 0, NULL, NULL, NULL)""",
            )

            VorvDatabase.MIGRATION_10_11.migrate(db)

            val columns = mutableListOf<String>()
            db.query("PRAGMA table_info(`flat_memory_imports`)").use { c ->
                while (c.moveToNext()) columns.add(c.getString(1))
            }
            assertEquals(
                listOf("rowId", "ts", "state", "updatedAt"),
                columns,
            )

            val indices = mutableListOf<String>()
            db.query("PRAGMA index_list(`flat_memory_imports`)").use { c ->
                while (c.moveToNext()) indices.add(c.getString(1))
            }
            assertTrue("the queue needs an index: $indices", indices.isNotEmpty())

            // The old row is queued, not left behind.
            db.query("SELECT rowId, ts, state FROM flat_memory_imports").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("keep-1", c.getString(0))
                assertEquals(123, c.getInt(1))
                assertEquals(0, c.getInt(2))
            }

            // The old fact is still there.
            db.query("SELECT content FROM knowledge WHERE id = 'keep-1'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("The key is in the chest.", c.getString(0))
            }

            // A row written after the upgrade queues itself.
            db.execSQL(
                """INSERT INTO knowledge (id, ts, topic, content, source, citationType, citationRef,
                   confidence, timesRecalled, lastRecalledAt, supersedesId, forgottenAt)
                   VALUES ('keep-2', 456, 'topic', 'Alice owns the bag.', 'memory_write', 'memory',
                   'keep-2', 0.9, 0, NULL, NULL, NULL)""",
            )
            db.query("SELECT state FROM flat_memory_imports WHERE rowId = 'keep-2'").use { c ->
                assertTrue("the new row must be queued", c.moveToFirst())
                assertEquals(0, c.getInt(0))
            }

            // A row that was imported and is now forgotten is retired for the
            // bridge to retract.
            db.execSQL("UPDATE flat_memory_imports SET state = 1 WHERE rowId = 'keep-1'")
            db.execSQL("UPDATE knowledge SET forgottenAt = 999 WHERE id = 'keep-1'")
            db.query("SELECT state FROM flat_memory_imports WHERE rowId = 'keep-1'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(2, c.getInt(0))
            }

            // A row that was never imported is not retired: the bridge simply
            // finds it inactive and lets it go.
            db.execSQL("UPDATE knowledge SET forgottenAt = 999 WHERE id = 'keep-2'")
            db.query("SELECT state FROM flat_memory_imports WHERE rowId = 'keep-2'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(0, c.getInt(0))
            }

            // The evidence index the bridge needs to find one row's evidence.
            val evidenceIndices = mutableListOf<String>()
            db.query("PRAGMA index_list(`evidence`)").use { c ->
                while (c.moveToNext()) evidenceIndices.add(c.getString(1))
            }
            assertTrue(
                "the bridge needs an index on citationRef: $evidenceIndices",
                evidenceIndices.contains("index_evidence_citationRef"),
            )
        } finally {
            db.close()
            context.deleteDatabase("flat-import-migration-10-11.db")
        }
    }

    @Test
    fun `database registers migration 10_11 and version 11`() {
        assertTrue(VorvDatabase.ALL_MIGRATIONS.contains(VorvDatabase.MIGRATION_10_11))
        assertEquals(11, VorvDatabase.MIGRATION_10_11.endVersion)
    }
}
