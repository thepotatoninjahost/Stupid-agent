package host.vorv.data

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Tests MIGRATION_1_2 directly: builds a v1-shaped tool_calls table by
 * executing the v1 DDL, runs the migration, and asserts the new column
 * exists and existing data survives (audit findings H-5 / M-7).
 *
 * This tests the real migration object used by the Room builder — the same
 * one production wires via addMigrations(). The destructive-fallback
 * behavior is gone, so this migration is the ONLY path from v1 data.
 *
 * `application = Application::class` — Robolectric instantiates the manifest
 * Application class by default, and VorvApplication eagerly initializes the
 * Android Keystore-backed SecretsStore, which Robolectric does not implement
 * (java.security.KeyStoreException). This test only exercises SQLite.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class MigrationTest {

    private val v1ToolCallsDdl = """
        CREATE TABLE IF NOT EXISTS `tool_calls` (
            `id` TEXT NOT NULL,
            `taskId` TEXT NOT NULL,
            `ts` INTEGER NOT NULL,
            `iteration` INTEGER NOT NULL,
            `toolName` TEXT NOT NULL,
            `inputJson` TEXT NOT NULL,
            `outputJson` TEXT NOT NULL,
            `exitCode` INTEGER NOT NULL,
            `durationMs` INTEGER NOT NULL,
            `errorMessage` TEXT,
            PRIMARY KEY(`id`)
        )
    """.trimIndent()

    private fun openDb(context: Context, name: String, createV1: Boolean): SupportSQLiteDatabase {
        val config = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(name)
            .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    if (createV1) db.execSQL(v1ToolCallsDdl)
                }
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
            })
            .build()
        return FrameworkSQLiteOpenHelperFactory().create(config).writableDatabase
    }

    @Test
    fun `migration adds outputFilePath column and preserves data`() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<Context>()
        val db = openDb(context, "migration-test.db", createV1 = true)
        try {
            // Seed a v1 row.
            db.execSQL(
                """INSERT INTO tool_calls (id, taskId, ts, iteration, toolName, inputJson, outputJson, exitCode, durationMs, errorMessage)
                   VALUES ('row-1', 'task-1', 12345, 1, 'file_read', '{}', 'hello', 0, 42, NULL)"""
            )

            // Run the real migration.
            VorvDatabase.MIGRATION_1_2.migrate(db)

            // Column exists.
            val cols = mutableListOf<String>()
            db.query("PRAGMA table_info(tool_calls)").use { c ->
                while (c.moveToNext()) cols.add(c.getString(1))
            }
            assertTrue("outputFilePath column must exist after migration", cols.contains("outputFilePath"))

            // Data survived.
            db.query("SELECT id, outputJson, outputFilePath FROM tool_calls WHERE id = 'row-1'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("hello", c.getString(1))
                assertTrue("outputFilePath must default to NULL", c.isNull(2))
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun `migration is idempotent-safe on an empty table`() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<Context>()
        val db = openDb(context, "migration-empty.db", createV1 = true)
        try {
            VorvDatabase.MIGRATION_1_2.migrate(db)
            db.query("SELECT COUNT(*) FROM tool_calls").use { c ->
                c.moveToFirst()
                assertEquals(0, c.getInt(0))
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun `database exposes all migrations`() {
        assertTrue(VorvDatabase.ALL_MIGRATIONS.contains(VorvDatabase.MIGRATION_1_2))
    }

    // ------------------------------------------- M1: v2 -> v3 chat_messages

    private val v2ToolCallsDdl = """
        CREATE TABLE IF NOT EXISTS `tool_calls` (
            `id` TEXT NOT NULL,
            `taskId` TEXT NOT NULL,
            `ts` INTEGER NOT NULL,
            `iteration` INTEGER NOT NULL,
            `toolName` TEXT NOT NULL,
            `inputJson` TEXT NOT NULL,
            `outputJson` TEXT NOT NULL,
            `exitCode` INTEGER NOT NULL,
            `durationMs` INTEGER NOT NULL,
            `errorMessage` TEXT,
            `outputFilePath` TEXT,
            PRIMARY KEY(`id`)
        )
    """.trimIndent()

    private fun openV2Db(context: Context, name: String): SupportSQLiteDatabase {
        val config = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(name)
            .callback(object : SupportSQLiteOpenHelper.Callback(2) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL(v2ToolCallsDdl)
                }
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
            })
            .build()
        return FrameworkSQLiteOpenHelperFactory().create(config).writableDatabase
    }

    @Test
    fun `migration 2_3 creates chat_messages and preserves existing data`() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<Context>()
        val db = openV2Db(context, "migration-2-3.db")
        try {
            db.execSQL(
                """INSERT INTO tool_calls (id, taskId, ts, iteration, toolName, inputJson, outputJson, exitCode, durationMs, errorMessage, outputFilePath)
                   VALUES ('keep-1', 'task-1', 12345, 1, 'shell', '{}', 'ok', 0, 42, NULL, NULL)"""
            )

            VorvDatabase.MIGRATION_2_3.migrate(db)

            // The new table exists with the exact expected columns.
            val cols = mutableListOf<String>()
            db.query("PRAGMA table_info(chat_messages)").use { c ->
                while (c.moveToNext()) cols.add(c.getString(1))
            }
            assertEquals(listOf("rowId", "id", "ts", "role", "content", "citationsJson"), cols)

            // Both indices exist: ts (lookup) and the UNIQUE id (replace).
            val idx = mutableListOf<String>()
            db.query("PRAGMA index_list(chat_messages)").use { c ->
                while (c.moveToNext()) idx.add(c.getString(1))
            }
            assertTrue("ts index must exist", idx.contains("index_chat_messages_ts"))
            assertTrue("unique id index must exist", idx.contains("index_chat_messages_id"))

            // Pre-existing data survived.
            db.query("SELECT COUNT(*) FROM tool_calls").use { c ->
                c.moveToFirst(); assertEquals(1, c.getInt(0))
            }

            // The new table accepts the production insert shape (rowId auto).
            db.execSQL(
                """INSERT INTO chat_messages (id, ts, role, content, citationsJson)
                   VALUES ('m-1', 1, 'user', 'hello', '[]')"""
            )
            db.query("SELECT content FROM chat_messages WHERE id = 'm-1'").use { c ->
                assertTrue(c.moveToFirst()); assertEquals("hello", c.getString(0))
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun `database exposes the 2_3 migration`() {
        assertTrue(VorvDatabase.ALL_MIGRATIONS.contains(VorvDatabase.MIGRATION_2_3))
    }

    // ------------------------------------------- v0.8.0: v3 -> v4 knowledge web

    /**
     * Opens a database that looks like v3 (tool_calls with outputFilePath +
     * chat_messages). MIGRATION_3_4 must add the knowledge-web tables
     * WITHOUT touching a single existing row.
     */
    private fun openV3Db(context: Context, name: String): SupportSQLiteDatabase {
        val config = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(name)
            .callback(object : SupportSQLiteOpenHelper.Callback(3) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL(v2ToolCallsDdl)
                    db.execSQL(
                        """CREATE TABLE IF NOT EXISTS `chat_messages` (
                            `rowId` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                            `id` TEXT NOT NULL,
                            `ts` INTEGER NOT NULL,
                            `role` TEXT NOT NULL,
                            `content` TEXT NOT NULL,
                            `citationsJson` TEXT NOT NULL
                        )""".trimIndent()
                    )
                }
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
            })
            .build()
        return FrameworkSQLiteOpenHelperFactory().create(config).writableDatabase
    }

    @Test
    fun `migration 3_4 creates the knowledge web and preserves all prior data`() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<Context>()
        val db = openV3Db(context, "migration-3-4.db")
        try {
            // Seed v3 data in BOTH existing tables.
            db.execSQL(
                """INSERT INTO tool_calls (id, taskId, ts, iteration, toolName, inputJson, outputJson, exitCode, durationMs, errorMessage, outputFilePath)
                   VALUES ('keep-1', 'task-1', 12345, 1, 'shell', '{}', 'ok', 0, 42, NULL, NULL)"""
            )
            db.execSQL(
                """INSERT INTO chat_messages (id, ts, role, content, citationsJson)
                   VALUES ('m-1', 1, 'user', 'remember the porch light', '[]')"""
            )

            VorvDatabase.MIGRATION_3_4.migrate(db)

            // All three new tables exist with the production column shape.
            for (table in listOf("knowledge_nodes", "knowledge_edges", "operator_profile")) {
                val cols = mutableListOf<String>()
                db.query("PRAGMA table_info($table)").use { c ->
                    while (c.moveToNext()) cols.add(c.getString(1))
                }
                assertTrue("$table must exist with columns, got $cols", cols.isNotEmpty())
            }
            val nodeCols = mutableListOf<String>()
            db.query("PRAGMA table_info(knowledge_nodes)").use { c ->
                while (c.moveToNext()) nodeCols.add(c.getString(1))
            }
            assertEquals(
                listOf("id", "ts", "kind", "topic", "content", "source", "citationType", "citationRef", "salience", "accessCount", "lastAccessedAt"),
                nodeCols,
            )

            // The unique triple-index on edges exists (Room's exact name).
            val idx = mutableListOf<String>()
            db.query("PRAGMA index_list(knowledge_edges)").use { c ->
                while (c.moveToNext()) idx.add(c.getString(1))
            }
            assertTrue(
                "unique (fromId,toId,relation) index must exist",
                idx.contains("index_knowledge_edges_fromId_toId_relation"),
            )

            // A node insert works via the production shape (auto uuid is
            // supplied by Kotlin; here raw SQL proves the table accepts it).
            db.execSQL(
                """INSERT INTO knowledge_nodes (id, ts, kind, topic, content, source, citationType, citationRef, salience, accessCount, lastAccessedAt)
                   VALUES ('n-1', 1, 'fact', 'porch', 'Porch light 7:15pm', 'chat-learned', 'memory', 'n-1', 0.9, 0, NULL)"""
            )

            // Pre-existing data survived untouched.
            db.query("SELECT COUNT(*) FROM tool_calls").use { c ->
                c.moveToFirst(); assertEquals(1, c.getInt(0))
            }
            db.query("SELECT content FROM chat_messages WHERE id = 'm-1'").use { c ->
                assertTrue(c.moveToFirst()); assertEquals("remember the porch light", c.getString(0))
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun `database exposes the 3_4 migration`() {
        assertTrue(VorvDatabase.ALL_MIGRATIONS.contains(VorvDatabase.MIGRATION_3_4))
    }

    // ------------------------------------------- v7: memory corrections

    /** The v6 `knowledge` table: the v7 entity without supersedesId. */
    private fun openV6Db(context: Context, name: String): SupportSQLiteDatabase {
        val config = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(name)
            .callback(object : SupportSQLiteOpenHelper.Callback(6) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL(
                        """CREATE TABLE IF NOT EXISTS `knowledge` (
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
                            PRIMARY KEY(`id`)
                        )""".trimIndent()
                    )
                }
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
            })
            .build()
        return FrameworkSQLiteOpenHelperFactory().create(config).writableDatabase
    }

    @Test
    fun `migration 6_7 adds supersedesId and preserves memories`() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<Context>()
        val db = openV6Db(context, "migration-6-7.db")
        try {
            db.execSQL(
                """INSERT INTO knowledge (id, ts, topic, content, source, citationType, citationRef, confidence, timesRecalled, lastRecalledAt)
                   VALUES ('k-1', 1, 'deployment-key', 'The deployment key is old.keystore.', 'user-taught', 'memory', 'k-1', 0.9, 2, NULL)"""
            )

            VorvDatabase.MIGRATION_6_7.migrate(db)

            val cols = mutableListOf<String>()
            db.query("PRAGMA table_info(knowledge)").use { c ->
                while (c.moveToNext()) cols.add(c.getString(1))
            }
            assertTrue("supersedesId must exist, got $cols", cols.contains("supersedesId"))

            val idx = mutableListOf<String>()
            db.query("PRAGMA index_list(knowledge)").use { c ->
                while (c.moveToNext()) idx.add(c.getString(1))
            }
            assertTrue(
                "supersedesId index must exist, got $idx",
                idx.contains("index_knowledge_supersedesId"),
            )

            // Existing memory survives, unmarked as superseded.
            db.query("SELECT content, confidence, timesRecalled, supersedesId FROM knowledge WHERE id = 'k-1'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("The deployment key is old.keystore.", c.getString(0))
                assertEquals(0.9f, c.getFloat(1), 0.0001f)
                assertEquals(2, c.getInt(2))
                assertTrue("legacy rows are active", c.isNull(3))
            }

            // The new link is writable and resolvable by the production query.
            db.execSQL(
                """INSERT INTO knowledge (id, ts, topic, content, source, citationType, citationRef, confidence, timesRecalled, lastRecalledAt, supersedesId)
                   VALUES ('k-2', 2, 'deployment-key', 'The deployment key is new.keystore.', 'user-correction', 'memory', 'k-2', 0.95, 0, NULL, 'k-1')"""
            )
            db.query("SELECT id FROM knowledge WHERE supersedesId = 'k-1' LIMIT 1").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("k-2", c.getString(0))
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun `database exposes the 6_7 migration`() {
        assertTrue(VorvDatabase.ALL_MIGRATIONS.contains(VorvDatabase.MIGRATION_6_7))
    }

    // ------------------------------------------- v8: explicit forgetting

    /** The v7 shape: `knowledge` has supersedesId, the web exists without a marker. */
    private fun openV7Db(context: Context, name: String): SupportSQLiteDatabase {
        val config = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(name)
            .callback(object : SupportSQLiteOpenHelper.Callback(7) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL(
                        """CREATE TABLE IF NOT EXISTS `knowledge` (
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
                            PRIMARY KEY(`id`)
                        )""".trimIndent()
                    )
                    db.execSQL(
                        """CREATE TABLE IF NOT EXISTS `knowledge_nodes` (
                            `id` TEXT NOT NULL,
                            `ts` INTEGER NOT NULL,
                            `kind` TEXT NOT NULL,
                            `topic` TEXT NOT NULL,
                            `content` TEXT NOT NULL,
                            `source` TEXT NOT NULL,
                            `citationType` TEXT NOT NULL,
                            `citationRef` TEXT NOT NULL,
                            `salience` REAL NOT NULL,
                            `accessCount` INTEGER NOT NULL,
                            `lastAccessedAt` INTEGER,
                            PRIMARY KEY(`id`)
                        )""".trimIndent()
                    )
                }
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
            })
            .build()
        return FrameworkSQLiteOpenHelperFactory().create(config).writableDatabase
    }

    @Test
    fun `migration 7_8 marks both memory stores and preserves their rows`() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<Context>()
        val db = openV7Db(context, "migration-7-8.db")
        try {
            db.execSQL(
                """INSERT INTO knowledge (id, ts, topic, content, source, citationType, citationRef, confidence, timesRecalled, lastRecalledAt, supersedesId)
                   VALUES ('k-1', 1, 'wifi', 'The wifi password is hunter2.', 'memory_write', 'memory', 'k-1', 0.9, 3, NULL, NULL)"""
            )
            db.execSQL(
                """INSERT INTO knowledge_nodes (id, ts, kind, topic, content, source, citationType, citationRef, salience, accessCount, lastAccessedAt)
                   VALUES ('n-1', 1, 'fact', 'wifi', 'Operator taught: the wifi password is hunter2.', 'chat-learned', 'memory', 'n-1', 0.9, 1, NULL)"""
            )

            VorvDatabase.MIGRATION_7_8.migrate(db)

            for (table in listOf("knowledge", "knowledge_nodes")) {
                val cols = mutableListOf<String>()
                db.query("PRAGMA table_info($table)").use { c ->
                    while (c.moveToNext()) cols.add(c.getString(1))
                }
                assertTrue("$table must gain forgottenAt, got $cols", cols.contains("forgottenAt"))
                db.query("SELECT forgottenAt FROM $table LIMIT 1").use { c ->
                    assertTrue(c.moveToFirst())
                    assertTrue("existing rows stay active", c.isNull(0))
                }
            }

            // Existing content survives untouched.
            db.query("SELECT content FROM knowledge WHERE id = 'k-1'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("The wifi password is hunter2.", c.getString(0))
            }

            // The marker excludes a row from the active predicate, without deleting it.
            db.execSQL("UPDATE knowledge SET forgottenAt = 123 WHERE id = 'k-1'")
            db.query("SELECT COUNT(*) FROM knowledge WHERE forgottenAt IS NULL").use { c ->
                c.moveToFirst(); assertEquals(0, c.getInt(0))
            }
            db.query("SELECT COUNT(*) FROM knowledge").use { c ->
                c.moveToFirst(); assertEquals(1, c.getInt(0))
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun `database exposes the 7_8 migration`() {
        assertTrue(VorvDatabase.ALL_MIGRATIONS.contains(VorvDatabase.MIGRATION_7_8))
    }

    // ------------------------------------------- A-110: the file opens through Room

    /**
     * A-110: reading PRAGMA columns proves the DDL ran, not that Room accepts
     * the result. This builds a complete v1 file, migrates it, and opens it
     * through the real database — Room's own schema validation is the check.
     */
    @Test
    fun `a migrated file opens through Room and serves its rows`() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<Context>()
        val name = "migration-room.db"
        context.deleteDatabase(name)
        val raw = openFullV1Db(context, name)
        try {
            raw.execSQL(
                """INSERT INTO tool_calls (id, taskId, ts, iteration, toolName, inputJson, outputJson, exitCode, durationMs, errorMessage)
                   VALUES ('row-1', 'task-1', 12345, 1, 'file_read', '{}', 'hello', 0, 42, NULL)"""
            )
        } finally {
            raw.close()
        }

        val db = androidx.room.Room.databaseBuilder(context, VorvDatabase::class.java, name)
            .addMigrations(*VorvDatabase.ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()
        try {
            val calls = kotlinx.coroutines.runBlocking { db.toolCallDao().forTask("task-1") }
            assertEquals("the migrated row must be readable through the DAO", 1, calls.size)
            assertEquals("hello", calls.single().outputJson)
            assertEquals(null, calls.single().outputFilePath)
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }

    /** The complete v1 schema: the entities Room had before any migration. */
    private fun openFullV1Db(context: Context, name: String): SupportSQLiteDatabase {
        val ddl = listOf(
            """CREATE TABLE IF NOT EXISTS `episodes` (
                `id` TEXT NOT NULL, `ts` INTEGER NOT NULL, `kind` TEXT NOT NULL,
                `summary` TEXT NOT NULL, `detailsJson` TEXT NOT NULL, PRIMARY KEY(`id`))""",
            "CREATE INDEX IF NOT EXISTS `index_episodes_ts` ON `episodes` (`ts`)",
            "CREATE INDEX IF NOT EXISTS `index_episodes_kind` ON `episodes` (`kind`)",
            """CREATE TABLE IF NOT EXISTS `knowledge` (
                `id` TEXT NOT NULL, `ts` INTEGER NOT NULL, `topic` TEXT NOT NULL,
                `content` TEXT NOT NULL, `source` TEXT NOT NULL, `citationType` TEXT NOT NULL,
                `citationRef` TEXT NOT NULL, `confidence` REAL NOT NULL,
                `timesRecalled` INTEGER NOT NULL, `lastRecalledAt` INTEGER,
                PRIMARY KEY(`id`))""",
            "CREATE INDEX IF NOT EXISTS `index_knowledge_topic` ON `knowledge` (`topic`)",
            "CREATE INDEX IF NOT EXISTS `index_knowledge_source` ON `knowledge` (`source`)",
            "CREATE INDEX IF NOT EXISTS `index_knowledge_citationType` ON `knowledge` (`citationType`)",
            """CREATE TABLE IF NOT EXISTS `skills` (
                `id` TEXT NOT NULL, `name` TEXT NOT NULL, `domain` TEXT NOT NULL,
                `level` INTEGER NOT NULL, `xp` INTEGER NOT NULL,
                `successCount` INTEGER NOT NULL, `failCount` INTEGER NOT NULL,
                `lastUsedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))""",
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_skills_name` ON `skills` (`name`)",
            "CREATE INDEX IF NOT EXISTS `index_skills_domain` ON `skills` (`domain`)",
            """CREATE TABLE IF NOT EXISTS `tasks` (
                `id` TEXT NOT NULL, `prompt` TEXT NOT NULL, `status` TEXT NOT NULL,
                `createdAt` INTEGER NOT NULL, `startedAt` INTEGER, `completedAt` INTEGER,
                `iterations` INTEGER NOT NULL, `summary` TEXT, `error` TEXT,
                PRIMARY KEY(`id`))""",
            "CREATE INDEX IF NOT EXISTS `index_tasks_status` ON `tasks` (`status`)",
            "CREATE INDEX IF NOT EXISTS `index_tasks_createdAt` ON `tasks` (`createdAt`)",
            v1ToolCallsDdl,
            "CREATE INDEX IF NOT EXISTS `index_tool_calls_taskId` ON `tool_calls` (`taskId`)",
            "CREATE INDEX IF NOT EXISTS `index_tool_calls_ts` ON `tool_calls` (`ts`)",
            "CREATE INDEX IF NOT EXISTS `index_tool_calls_toolName` ON `tool_calls` (`toolName`)",
            """CREATE TABLE IF NOT EXISTS `artifacts` (
                `id` TEXT NOT NULL, `taskId` TEXT NOT NULL, `ts` INTEGER NOT NULL,
                `name` TEXT NOT NULL, `language` TEXT NOT NULL, `contentUri` TEXT,
                `contentPreview` TEXT NOT NULL, `fullContent` TEXT NOT NULL,
                PRIMARY KEY(`id`))""",
            "CREATE INDEX IF NOT EXISTS `index_artifacts_taskId` ON `artifacts` (`taskId`)",
            "CREATE INDEX IF NOT EXISTS `index_artifacts_ts` ON `artifacts` (`ts`)",
            """CREATE VIRTUAL TABLE IF NOT EXISTS `knowledge_fts` USING FTS4(
                `topic` TEXT NOT NULL, `content` TEXT NOT NULL, content=`knowledge`)""",
        )
        val config = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(name)
            .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    ddl.forEach { db.execSQL(it) }
                }
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
            })
            .build()
        return FrameworkSQLiteOpenHelperFactory().create(config).writableDatabase
    }
}
