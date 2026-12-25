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

/** Migration 9 -> 10 adds the reasoning-core tables without losing old data. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class ReasonMigrationTest {

    private val v9KnowledgeDdl = """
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

    private fun openV9(context: Context, name: String): SupportSQLiteDatabase {
        val config = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(name)
            .callback(object : SupportSQLiteOpenHelper.Callback(9) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL(v9KnowledgeDdl)
                }
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
            })
            .build()
        return FrameworkSQLiteOpenHelperFactory().create(config).writableDatabase
    }

    @Test
    fun `migration 9_10 creates reasoning tables and preserves old rows`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = openV9(context, "reason-migration-9-10.db")
        try {
            db.execSQL(
                """INSERT INTO knowledge (id, ts, topic, content, source, citationType, citationRef,
                   confidence, timesRecalled, lastRecalledAt, supersedesId, forgottenAt)
                   VALUES ('keep-1', 123, 'topic', 'The key is in the chest.', 'user', 'memory', 'keep-1', 0.9, 0, NULL, NULL, NULL)""",
            )

            VorvDatabase.MIGRATION_9_10.migrate(db)

            val expected = mapOf(
                "beliefs" to listOf(
                    "termKey", "subject", "relation", "objectValue", "positive", "negative",
                    "updatedAt", "salience", "accessCount", "lastAccessedAt",
                ),
                "evidence" to listOf(
                    "id", "beliefKey", "source", "weight", "negated", "taskId",
                    "citationType", "citationRef", "at", "retractedAt",
                ),
                "procedures" to listOf(
                    "id", "name", "stepsJson", "preconditionsJson", "postcondition",
                    "toolFingerprint", "status", "verifiedTaskId", "successCount", "failCount",
                    "createdAt", "updatedAt",
                ),
                "procedure_uses" to listOf("id", "procedureId", "taskId", "ok", "reason", "at"),
            )
            for ((table, columns) in expected) {
                val got = mutableListOf<String>()
                db.query("PRAGMA table_info(`$table`)").use { c ->
                    while (c.moveToNext()) got.add(c.getString(1))
                }
                assertEquals("columns of $table", columns, got)
                val idx = mutableListOf<String>()
                db.query("PRAGMA index_list(`$table`)").use { c ->
                    while (c.moveToNext()) idx.add(c.getString(1))
                }
                assertTrue("$table must have an index: $idx", idx.isNotEmpty())
            }

            db.query("SELECT content FROM knowledge WHERE id = 'keep-1'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("The key is in the chest.", c.getString(0))
            }
            db.execSQL(
                """INSERT INTO beliefs (termKey, subject, relation, objectValue, positive, negative,
                   updatedAt, salience, accessCount, lastAccessedAt)
                   VALUES ('key|located-in|chest', 'key', 'located-in', 'chest', 2.4, 0.0, 10, 0.8, 1, 10)""",
            )
            db.execSQL(
                """INSERT INTO evidence (id, beliefKey, source, weight, negated, taskId, citationType,
                   citationRef, at, retractedAt)
                   VALUES ('e1', 'key|located-in|chest', 'user', 0.6, 0, NULL, 'memory', NULL, 10, NULL)""",
            )
            db.query("SELECT COUNT(*) FROM evidence").use { c ->
                c.moveToFirst(); assertEquals(1, c.getInt(0))
            }
        } finally {
            db.close()
            context.deleteDatabase("reason-migration-9-10.db")
        }
    }

    @Test
    fun `database registers migration 9_10 and version 10`() {
        assertTrue(VorvDatabase.ALL_MIGRATIONS.contains(VorvDatabase.MIGRATION_9_10))
        assertEquals(10, VorvDatabase.MIGRATION_9_10.endVersion)
    }
}
