package host.vorv.data

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import host.vorv.data.dao.*
import host.vorv.data.entity.*

@Database(
    entities = [
        Episode::class,
        KnowledgeEntry::class,
        KnowledgeFts::class,
        Skill::class,
        AgentTask::class,
        ToolCall::class,
        Artifact::class,
        ChatMessageEntity::class,
        KnowledgeNodeEntity::class,
        KnowledgeEdgeEntity::class,
        OperatorProfileEntity::class,
        LearningRowEntity::class,
        TrainingRunEntity::class,
        MemoryVectorEntity::class,
        BeliefEntity::class,
        EvidenceEntity::class,
        ProcedureEntity::class,
        ProcedureUseEntity::class,
        FlatMemoryImportEntity::class,
    ],
    version = 11,
    // Schema JSON export is deliberately OFF: it's tooling sugar, and the
    // KSP arg-based export path is flaky across variants in clean CI
    // environments (Room 2.6.1 "Empty schema file" in kspReleaseKotlin).
    // The migration itself is real and directly tested — see MigrationTest,
    // which builds a v1 database, runs MIGRATION_1_2 and asserts the column
    // + data survival without needing schema snapshots.
    exportSchema = false,
)
abstract class VorvDatabase : RoomDatabase() {
    abstract fun episodeDao(): EpisodeDao
    abstract fun knowledgeDao(): KnowledgeDao
    abstract fun skillDao(): SkillDao
    abstract fun taskDao(): TaskDao
    abstract fun toolCallDao(): ToolCallDao
    abstract fun artifactDao(): ArtifactDao
    abstract fun chatMessageDao(): ChatMessageDao
    abstract fun knowledgeGraphDao(): KnowledgeGraphDao
    abstract fun learningDao(): LearningDao
    abstract fun trainingRunDao(): TrainingRunDao
    abstract fun memoryVectorDao(): MemoryVectorDao
    abstract fun reasonDao(): ReasonDao
    abstract fun flatMemoryImportDao(): FlatMemoryImportDao

    companion object {
        /**
         * v1 → v2 (audit finding H-5 / M-7): tool_calls gains a nullable
         * outputFilePath column so full tool outputs can live in a file while
         * the DB keeps a 2000-char preview.
         *
         * There is deliberately NO fallbackToDestructiveMigration anywhere in
         * the app: silently wiping the user's memory/tasks on a schema bump is
         * data loss, not a migration.
         */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE tool_calls ADD COLUMN outputFilePath TEXT")
            }
        }

        /**
         * v2 → v3 (code review M1, 2026-11): the chat_messages table — chat
         * history becomes persistent. Fresh CREATE on upgrade; existing data
         * untouched. rowId is the autoincrement PK (insertion-order tiebreak,
         * explicit because Room cannot query SQLite's implicit rowid); id is
         * UNIQUE so re-inserting a logical message replaces its row.
         */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    """CREATE TABLE IF NOT EXISTS `chat_messages` (
                        `rowId` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `id` TEXT NOT NULL,
                        `ts` INTEGER NOT NULL,
                        `role` TEXT NOT NULL,
                        `content` TEXT NOT NULL,
                        `citationsJson` TEXT NOT NULL
                    )""".trimIndent()
                )
                database.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_chat_messages_ts` ON `chat_messages` (`ts`)"
                )
                database.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_chat_messages_id` ON `chat_messages` (`id`)"
                )
            }
        }

        /**
         * v3 → v4 (owner spec, 2026-11-09): the knowledge web — nodes, edges,
         * and the single-operator profile. Fresh CREATEs on upgrade; existing
         * tables (including the flat `knowledge` memory) are untouched — the
         * web is a new associative layer, not a replacement.
         */
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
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
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_knowledge_nodes_kind` ON `knowledge_nodes` (`kind`)")
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_knowledge_nodes_topic` ON `knowledge_nodes` (`topic`)")
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_knowledge_nodes_ts` ON `knowledge_nodes` (`ts`)")
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_knowledge_nodes_salience` ON `knowledge_nodes` (`salience`)")
                database.execSQL(
                    """CREATE TABLE IF NOT EXISTS `knowledge_edges` (
                        `id` TEXT NOT NULL,
                        `fromId` TEXT NOT NULL,
                        `toId` TEXT NOT NULL,
                        `relation` TEXT NOT NULL,
                        `weight` REAL NOT NULL,
                        `ts` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )""".trimIndent()
                )
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_knowledge_edges_fromId` ON `knowledge_edges` (`fromId`)")
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_knowledge_edges_toId` ON `knowledge_edges` (`toId`)")
                database.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_knowledge_edges_fromId_toId_relation` " +
                        "ON `knowledge_edges` (`fromId`, `toId`, `relation`)"
                )
                database.execSQL(
                    """CREATE TABLE IF NOT EXISTS `operator_profile` (
                        `id` TEXT NOT NULL,
                        `name` TEXT NOT NULL,
                        `learnedFrom` TEXT NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )""".trimIndent()
                )
            }
        }

        /**
         * v4 → v5 (plan Step 6): the learning ledger. A fresh table; nothing
         * existing moves. dedupeKey is UNIQUE for the same reason chat ids are:
         * a repeat must strengthen a fact, never duplicate it.
         */
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    """CREATE TABLE IF NOT EXISTS `learning_rows` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `ts` INTEGER NOT NULL,
                        `kind` TEXT NOT NULL,
                        `sessionId` TEXT NOT NULL,
                        `inputText` TEXT NOT NULL,
                        `outputText` TEXT NOT NULL,
                        `toolCsv` TEXT NOT NULL,
                        `ok` INTEGER,
                        `errorClass` TEXT,
                        `engineLabel` TEXT NOT NULL,
                        `sourceUrl` TEXT,
                        `quote` TEXT,
                        `weight` REAL NOT NULL,
                        `dedupeKey` TEXT NOT NULL,
                        `split` TEXT NOT NULL,
                        `tokenCount` INTEGER NOT NULL
                    )""".trimIndent()
                )
                database.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_learning_rows_dedupeKey` ON `learning_rows` (`dedupeKey`)")
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_learning_rows_ts` ON `learning_rows` (`ts`)")
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_learning_rows_kind` ON `learning_rows` (`kind`)")
            }
        }

        /**
         * v5 → v6 (plan Step 9): the training-run log. A fresh table, so a
         * run that fails or is refused is visible afterwards instead of
         * disappearing into a log file nobody reads.
         */
        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    """CREATE TABLE IF NOT EXISTS `training_runs` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `startedAt` INTEGER NOT NULL,
                        `finishedAt` INTEGER,
                        `state` TEXT NOT NULL,
                        `generation` INTEGER NOT NULL,
                        `rung` TEXT NOT NULL,
                        `steps` INTEGER NOT NULL,
                        `corpusRows` INTEGER NOT NULL,
                        `trainLoss` REAL,
                        `valLoss` REAL,
                        `seconds` REAL,
                        `message` TEXT NOT NULL,
                        `decision` TEXT NOT NULL
                    )""".trimIndent()
                )
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_training_runs_startedAt` ON `training_runs` (`startedAt`)")
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_training_runs_generation` ON `training_runs` (`generation`)")
            }
        }

        /**
         * v6 → v7: a correction names the memory it replaces. The column is
         * nullable; existing rows keep their meaning and remain active. The
         * index keeps the "is this row superseded?" check cheap on a phone.
         */
        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE knowledge ADD COLUMN supersedesId TEXT")
                database.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_knowledge_supersedesId` ON `knowledge` (`supersedesId`)"
                )
            }
        }

        /**
         * v7 → v8: explicit forgetting. Both memory stores gain a nullable
         * `forgottenAt` timestamp. A forgotten row is kept for audit and
         * excluded from every active query — the flat memory and the
         * associative web are retired together by MemoryLearner. Separate
         * from supersession, which has a replacement value; forgetting does
         * not.
         */
        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE knowledge ADD COLUMN forgottenAt INTEGER")
                database.execSQL("ALTER TABLE knowledge_nodes ADD COLUMN forgottenAt INTEGER")
            }
        }

        /**
         * v8 → v9: the meaning index. A fresh table beside the notes; nothing
         * existing moves, and an empty index is filled on the next lookup.
         * Every vector is keyed by its note and its model, so an upgrade never
         * mixes number lists from two models.
         */
        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    """CREATE TABLE IF NOT EXISTS `memory_vectors` (
                        `memoryId` TEXT NOT NULL,
                        `model` TEXT NOT NULL,
                        `contentHash` TEXT NOT NULL,
                        `dim` INTEGER NOT NULL,
                        `vector` BLOB NOT NULL,
                        `ts` INTEGER NOT NULL,
                        PRIMARY KEY(`memoryId`)
                    )""".trimIndent()
                )
                database.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_memory_vectors_model` ON `memory_vectors` (`model`)"
                )
            }
        }

        /**
         * v9 → v10: the reasoning core tables — beliefs, append-only evidence,
         * verified procedures and their uses. Fresh tables only; existing rows
         * in every earlier table stay untouched.
         */
        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    """CREATE TABLE IF NOT EXISTS `beliefs` (
                        `termKey` TEXT NOT NULL,
                        `subject` TEXT NOT NULL,
                        `relation` TEXT NOT NULL,
                        `objectValue` TEXT NOT NULL,
                        `positive` REAL NOT NULL,
                        `negative` REAL NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        `salience` REAL NOT NULL,
                        `accessCount` INTEGER NOT NULL,
                        `lastAccessedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`termKey`)
                    )""".trimIndent()
                )
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_beliefs_subject` ON `beliefs` (`subject`)")
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_beliefs_relation` ON `beliefs` (`relation`)")
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_beliefs_updatedAt` ON `beliefs` (`updatedAt`)")
                database.execSQL(
                    """CREATE TABLE IF NOT EXISTS `evidence` (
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
                    )""".trimIndent()
                )
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_evidence_beliefKey` ON `evidence` (`beliefKey`)")
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_evidence_at` ON `evidence` (`at`)")
                database.execSQL(
                    """CREATE TABLE IF NOT EXISTS `procedures` (
                        `id` TEXT NOT NULL,
                        `name` TEXT NOT NULL,
                        `stepsJson` TEXT NOT NULL,
                        `preconditionsJson` TEXT NOT NULL,
                        `postcondition` TEXT NOT NULL,
                        `toolFingerprint` TEXT NOT NULL,
                        `status` TEXT NOT NULL,
                        `verifiedTaskId` TEXT NOT NULL,
                        `successCount` INTEGER NOT NULL,
                        `failCount` INTEGER NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )""".trimIndent()
                )
                database.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_procedures_name` ON `procedures` (`name`)"
                )
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_procedures_updatedAt` ON `procedures` (`updatedAt`)")
                database.execSQL(
                    """CREATE TABLE IF NOT EXISTS `procedure_uses` (
                        `id` TEXT NOT NULL,
                        `procedureId` TEXT NOT NULL,
                        `taskId` TEXT NOT NULL,
                        `ok` INTEGER NOT NULL,
                        `reason` TEXT NOT NULL,
                        `at` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )""".trimIndent()
                )
                database.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_procedure_uses_procedureId` ON `procedure_uses` (`procedureId`)"
                )
                database.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_procedure_uses_taskId` ON `procedure_uses` (`taskId`)"
                )
            }
        }

        /**
         * v10 → v11: the flat-memory import queue.
         *
         * The truth layer used to read the newest N rows of `knowledge` on
         * every turn, so a row older than that window could never reach the
         * truth layer at all — a fact the user stored could simply be
         * unreachable. The queue is the fix: one ledger row per stored flat
         * row, so the bridge can drain the backlog in bounded batches and
         * finish it, across restarts.
         *
         * The triggers that write to the queue are created here for upgraded
         * databases; a fresh database gets them from the bridge itself,
         * because Room writes the tables and not the triggers. Every stored
         * row is queued by the backfill below, so no row is left behind.
         */
        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    """CREATE TABLE IF NOT EXISTS `flat_memory_imports` (
                        `rowId` TEXT NOT NULL,
                        `ts` INTEGER NOT NULL,
                        `state` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`rowId`)
                    )""".trimIndent()
                )
                database.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_flat_memory_imports_state_ts` " +
                        "ON `flat_memory_imports` (`state`, `ts`)"
                )
                database.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_evidence_citationRef` ON `evidence` (`citationRef`)"
                )
                for (trigger in FlatImportTriggers.ALL) {
                    database.execSQL(trigger)
                }
                database.execSQL(
                    """INSERT OR IGNORE INTO `flat_memory_imports` (`rowId`, `ts`, `state`, `updatedAt`)
                       SELECT `id`, `ts`, 0, `ts` FROM `knowledge`"""
                )
            }
        }

        val ALL_MIGRATIONS = arrayOf(
            MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7,
            MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11,
        )
    }
}
