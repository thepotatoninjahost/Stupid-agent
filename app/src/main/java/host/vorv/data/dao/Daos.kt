package host.vorv.data.dao

import androidx.room.*
import host.vorv.data.entity.*
import kotlinx.coroutines.flow.Flow

@Dao
interface EpisodeDao {
    @Insert suspend fun insert(episode: Episode)
    @Query("SELECT * FROM episodes ORDER BY ts DESC LIMIT :limit")
    fun observeRecent(limit: Int = 100): Flow<List<Episode>>
    @Query("SELECT * FROM episodes ORDER BY ts DESC LIMIT :limit")
    suspend fun recent(limit: Int = 100): List<Episode>
    /** Retention cleanup (audit: data retention). Returns rows removed. */
    @Query("DELETE FROM episodes WHERE ts < :cutoff")
    suspend fun deleteOlderThan(cutoff: Long): Int
}

@Dao
interface KnowledgeDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entry: KnowledgeEntry)

    @Update suspend fun update(entry: KnowledgeEntry)

    @Delete suspend fun delete(entry: KnowledgeEntry)

    @Query("SELECT * FROM knowledge ORDER BY ts DESC LIMIT :limit")
    fun observeRecent(limit: Int = 100): Flow<List<KnowledgeEntry>>

    @Query("SELECT * FROM knowledge WHERE id = :id LIMIT 1")
    suspend fun get(id: String): KnowledgeEntry?

    /**
     * Active row by id: not forgotten and not replaced by a correction.
     * Finding 13: recall by id must use this, never the unfiltered [get].
     */
    @Query("""
        SELECT k.* FROM knowledge k
        WHERE k.id = :id
          AND k.forgottenAt IS NULL
          AND NOT EXISTS (SELECT 1 FROM knowledge s WHERE s.supersedesId = k.id)
        LIMIT 1
    """)
    suspend fun getActive(id: String): KnowledgeEntry?

    /**
     * FTS search across topic + content. Returns top-K by recency.
     * Used by memory_recall tool.
     */
    @Query("""
        SELECT k.* FROM knowledge k
        JOIN knowledge_fts f ON k.rowid = f.rowid
        WHERE knowledge_fts MATCH :query
        ORDER BY k.ts DESC
        LIMIT :limit
    """)
    suspend fun searchFts(query: String, limit: Int = 5): List<KnowledgeEntry>

    /**
     * FTS search over rows that no correction has replaced.
     *
     * A correction writes a new row with `supersedesId` pointing at the old
     * one; the old row stays for history but must not answer a recall.
     */
    @Query("""
        SELECT k.* FROM knowledge k
        JOIN knowledge_fts f ON k.rowid = f.rowid
        WHERE knowledge_fts MATCH :query
          AND k.forgottenAt IS NULL
          AND NOT EXISTS (SELECT 1 FROM knowledge s WHERE s.supersedesId = k.id)
        ORDER BY k.ts DESC
        LIMIT :limit
    """)
    suspend fun searchFtsActive(query: String, limit: Int = 5): List<KnowledgeEntry>

    /**
     * Every active row matching [query], with no recency window.
     *
     * The relation walk asks this once per entity it reaches. A newest-N
     * window is the wrong bound there: an old premise would silently vanish
     * from a chain whose terminal row is new. The query itself bounds the
     * result — it names one entity — not an arbitrary row count.
     */
    @Query("""
        SELECT k.* FROM knowledge k
        JOIN knowledge_fts f ON k.rowid = f.rowid
        WHERE knowledge_fts MATCH :query
          AND k.forgottenAt IS NULL
          AND NOT EXISTS (SELECT 1 FROM knowledge s WHERE s.supersedesId = k.id)
        ORDER BY k.ts DESC
    """)
    suspend fun searchFtsActiveAll(query: String): List<KnowledgeEntry>

    @Query("SELECT * FROM knowledge WHERE topic LIKE '%' || :query || '%' OR content LIKE '%' || :query || '%' ORDER BY ts DESC LIMIT :limit")
    suspend fun searchLike(query: String, limit: Int = 5): List<KnowledgeEntry>

    /** LIKE search over rows that no correction has replaced. */
    @Query("""
        SELECT k.* FROM knowledge k
        WHERE (k.topic LIKE '%' || :query || '%' OR k.content LIKE '%' || :query || '%')
          AND k.forgottenAt IS NULL
          AND NOT EXISTS (SELECT 1 FROM knowledge s WHERE s.supersedesId = k.id)
        ORDER BY k.ts DESC
        LIMIT :limit
    """)
    suspend fun searchLikeActive(query: String, limit: Int = 5): List<KnowledgeEntry>

    /**
     * Rows that can still answer: not superseded, not explicitly forgotten.
     * Used by the loose fallback and by forget-target resolution.
     */
    @Query("""
        SELECT k.* FROM knowledge k
        WHERE k.forgottenAt IS NULL
          AND NOT EXISTS (SELECT 1 FROM knowledge s WHERE s.supersedesId = k.id)
        ORDER BY k.ts DESC
        LIMIT :limit
    """)
    suspend fun activeRecent(limit: Int = 200): List<KnowledgeEntry>

    /** Every active row, with no window: the upgrade repair mirrors all of them. */
    @Query("""
        SELECT k.* FROM knowledge k
        WHERE k.forgottenAt IS NULL
          AND NOT EXISTS (SELECT 1 FROM knowledge s WHERE s.supersedesId = k.id)
        ORDER BY k.ts DESC
    """)
    suspend fun activeAll(): List<KnowledgeEntry>

    /**
     * The newest active rows, with a window. The flat-memory bridge runs on
     * the turn path, so it must not pull the whole table on every message.
     */
    @Query("""
        SELECT k.* FROM knowledge k
        WHERE k.forgottenAt IS NULL
          AND NOT EXISTS (SELECT 1 FROM knowledge s WHERE s.supersedesId = k.id)
        ORDER BY k.ts DESC
        LIMIT :limit
    """)
    suspend fun activeAll(limit: Int): List<KnowledgeEntry>

    /**
     * Explicit forget. The row stays for audit; every active query excludes it.
     * Returns the number of rows changed (0 when already forgotten or absent).
     */
    @Query("UPDATE knowledge SET forgottenAt = :ts WHERE id = :id AND forgottenAt IS NULL")
    suspend fun forget(id: String, ts: Long = System.currentTimeMillis()): Int

    /** The row that names [id] as its predecessor, if one exists. */
    @Query("SELECT * FROM knowledge WHERE supersedesId = :id LIMIT 1")
    suspend fun supersededBy(id: String): KnowledgeEntry?

    @Query("UPDATE knowledge SET timesRecalled = timesRecalled + 1, lastRecalledAt = :ts WHERE id = :id")
    suspend fun markRecalled(id: String, ts: Long = System.currentTimeMillis())

    @Query("SELECT COUNT(*) FROM knowledge")
    suspend fun count(): Int
}

/**
 * The stored meaning of each note. Room's own table, so a lookup reads the
 * phone first and sends only the question to the cloud.
 */
@Dao
interface MemoryVectorDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(vector: MemoryVectorEntity)

    /** Vectors of one model only: two vector spaces are never compared. */
    @Query("SELECT * FROM memory_vectors WHERE model = :model")
    suspend fun byModel(model: String): List<MemoryVectorEntity>

    @Query("SELECT * FROM memory_vectors WHERE memoryId = :id LIMIT 1")
    suspend fun get(id: String): MemoryVectorEntity?

    @Query("DELETE FROM memory_vectors WHERE memoryId = :id")
    suspend fun delete(id: String)
}

@Dao
interface SkillDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(skill: Skill)

    /**
     * INSERT OR IGNORE keyed on the unique index over skills.name.
     * Kernel calls this before every recordSuccess/recordFailure so stats
     * updates never silently no-op for a tool that wasn't bootstrapped yet
     * (audit findings M-8 / M-9).
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun ensureExists(skill: Skill)

    @Query("SELECT * FROM skills WHERE name = :name LIMIT 1")
    suspend fun getByName(name: String): Skill?

    @Query("SELECT * FROM skills ORDER BY level DESC, xp DESC")
    fun observeAll(): Flow<List<Skill>>

    /**
     * A-43: the level is stored with the XP that buys it, not left at the
     * default 1. SQLite divides two integers as integers, so this is
     * `1 + floor((xp + 5) / 100)` and matches the Memory screen's 100-XP step.
     */
    @Query(
        "UPDATE skills SET successCount = successCount + 1, xp = xp + 5, " +
            "level = 1 + ((xp + 5) / 100), lastUsedAt = :ts WHERE name = :name",
    )
    suspend fun recordSuccess(name: String, ts: Long = System.currentTimeMillis())

    /**
     * A-43: rows written before the level had a writer hold `level = 1` even
     * with hundreds of XP. Recompute every such row once at boot; the WHERE
     * clause keeps the write to rows that are actually stale.
     */
    @Query("UPDATE skills SET level = 1 + (xp / 100) WHERE level != 1 + (xp / 100)")
    suspend fun repairLevels(): Int

    @Query("UPDATE skills SET failCount = failCount + 1, lastUsedAt = :ts WHERE name = :name")
    suspend fun recordFailure(name: String, ts: Long = System.currentTimeMillis())
}

@Dao
interface TaskDao {
    @Insert suspend fun insert(task: AgentTask): Long
    @Update suspend fun update(task: AgentTask)
    @Query("SELECT * FROM tasks ORDER BY createdAt DESC LIMIT :limit")
    fun observeRecent(limit: Int = 100): Flow<List<AgentTask>>
    @Query("SELECT * FROM tasks WHERE id = :id LIMIT 1")
    suspend fun get(id: String): AgentTask?
    @Query("SELECT * FROM tasks WHERE status = 'queued' ORDER BY createdAt ASC LIMIT 1")
    suspend fun nextQueued(): AgentTask?
    @Query("SELECT * FROM tasks WHERE status = 'in_progress' ORDER BY createdAt ASC LIMIT 1")
    suspend fun currentInprogress(): AgentTask?
    @Query("UPDATE tasks SET status = :status WHERE id = :id")
    suspend fun setStatus(id: String, status: String)
    @Query("UPDATE tasks SET iterations = :iterations WHERE id = :id")
    suspend fun setIterations(id: String, iterations: Int)
    @Query("UPDATE tasks SET summary = :summary, status = :status, completedAt = :ts WHERE id = :id")
    suspend fun complete(id: String, summary: String, status: String = "completed", ts: Long = System.currentTimeMillis())
    @Query("UPDATE tasks SET error = :error, status = 'failed', completedAt = :ts WHERE id = :id")
    suspend fun fail(id: String, error: String, ts: Long = System.currentTimeMillis())
    /** Order 9: a resumed app job reuses its earlier failed row instead of adding a second one. */
    @Query("SELECT * FROM tasks WHERE prompt = :prompt AND status != 'completed' ORDER BY createdAt DESC LIMIT 1")
    suspend fun latestReopenableForPrompt(prompt: String): AgentTask?
    @Query(
        "UPDATE tasks SET status = 'in_progress', summary = NULL, error = NULL, completedAt = NULL, " +
            "startedAt = :ts WHERE id = :id",
    )
    suspend fun reopen(id: String, ts: Long = System.currentTimeMillis())
    /** Order 9: a finished saved job corrects old failed rows with the same request. */
    @Query(
        "UPDATE tasks SET summary = :summary, error = NULL, status = 'completed', completedAt = :ts " +
            "WHERE prompt = :prompt AND status != 'completed'",
    )
    suspend fun completeOpenForPrompt(prompt: String, summary: String, ts: Long = System.currentTimeMillis())
    /**
     * 0.9.48: a process that died left its task row IN_PROGRESS. No task can
     * still be running before this process starts one, so boot fails them with
     * an honest sentence instead of leaving them looking active forever.
     */
    @Query(
        "UPDATE tasks SET error = :error, status = 'failed', completedAt = :ts " +
            "WHERE status = 'in_progress' AND (startedAt IS NULL OR startedAt < :before)",
    )
    suspend fun failRunningBefore(before: Long, error: String, ts: Long = System.currentTimeMillis()): Int
    /** Retention cleanup (audit: data retention). Returns rows removed. */
    @Query("DELETE FROM tasks WHERE completedAt IS NOT NULL AND completedAt < :cutoff")
    suspend fun deleteCompletedBefore(cutoff: Long): Int
}

@Dao
interface ToolCallDao {
    @Insert suspend fun insert(call: ToolCall)
    @Query("SELECT * FROM tool_calls WHERE taskId = :taskId ORDER BY iteration ASC, ts ASC")
    fun observeForTask(taskId: String): Flow<List<ToolCall>>
    @Query("SELECT * FROM tool_calls WHERE taskId = :taskId ORDER BY iteration ASC, ts ASC")
    suspend fun forTask(taskId: String): List<ToolCall>
    @Query("SELECT * FROM tool_calls ORDER BY ts DESC LIMIT :limit")
    fun observeRecent(limit: Int = 100): Flow<List<ToolCall>>
    /** Retention cleanup (audit: data retention). Returns rows removed. */
    @Query("DELETE FROM tool_calls WHERE ts < :cutoff")
    suspend fun deleteOlderThan(cutoff: Long): Int
}

@Dao
interface ArtifactDao {
    @Insert suspend fun insert(artifact: Artifact)
    @Query("SELECT * FROM artifacts WHERE taskId = :taskId ORDER BY ts ASC")
    fun observeForTask(taskId: String): Flow<List<Artifact>>
    @Query("SELECT * FROM artifacts ORDER BY ts DESC LIMIT :limit")
    fun observeRecent(limit: Int = 100): Flow<List<Artifact>>
    @Query("SELECT * FROM artifacts WHERE id = :id LIMIT 1")
    suspend fun get(id: String): Artifact?
}

/**
 * M1 (code review, 2026-11): persisted chat history access. [ChatMessageEntity.rowId]
 * is the tiebreak so same-millisecond messages (user echo + busy hint) reload
 * in the order they were written. The window keeps the NEWEST [limit]
 * messages (inner query DESC), then presents them chronologically (outer
 * ASC) — a bounded RECENT window, not the oldest N.
 */
@Dao
interface ChatMessageDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(msg: ChatMessageEntity): Long

    @Query(
        "UPDATE chat_messages SET ts = :ts, role = :role, content = :content, " +
            "citationsJson = :citations WHERE id = :id",
    )
    suspend fun updateById(id: String, ts: Long, role: String, content: String, citations: String)

    /**
     * The same logical message stored twice is an update, not a replacement.
     * REPLACE deleted the row and inserted a new one with a new rowId, so an
     * edited message moved to the end of [loadRecent]'s same-millisecond order
     * (code review finding 3). IGNORE + UPDATE keeps the original rowId.
     */
    @Transaction
    suspend fun insert(msg: ChatMessageEntity) {
        if (insertIfAbsent(msg) == -1L) {
            updateById(msg.id, msg.ts, msg.role, msg.content, msg.citationsJson)
        }
    }

    @Query("SELECT * FROM (SELECT * FROM chat_messages ORDER BY ts DESC, rowId DESC LIMIT :limit) ORDER BY ts ASC, rowId ASC")
    suspend fun loadRecent(limit: Int = 500): List<ChatMessageEntity>

    @Query("SELECT COUNT(*) FROM chat_messages")
    suspend fun count(): Int

    @Query("DELETE FROM chat_messages")
    suspend fun clearAll()
}

/**
 * Step 6: the learning ledger table. One row per distinct fact; a repeat
 * updates its weight instead of inserting a copy.
 */
@Dao
interface LearningDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: host.vorv.data.entity.LearningRowEntity): Long

    @Query("SELECT * FROM learning_rows WHERE dedupeKey = :key LIMIT 1")
    suspend fun byKey(key: String): host.vorv.data.entity.LearningRowEntity?

    @Query("SELECT * FROM learning_rows ORDER BY ts ASC, id ASC")
    suspend fun all(): List<host.vorv.data.entity.LearningRowEntity>

    @Query("SELECT COUNT(*) FROM learning_rows")
    suspend fun count(): Int

    @Query("SELECT COUNT(*) FROM learning_rows WHERE kind IN ('CHAT_ASSISTANT','CORRECTION','TEACHER_DISTIL','PLAN','PATCH')")
    suspend fun answerableCount(): Int

    // C-3 (code review, 2026-11-20): the hold-out set is persisted so it can
    // only grow. Room has no "mark one" helper for this — the split is a column
    // of a row that already exists.
    @Query("UPDATE learning_rows SET split = 'VAL' WHERE dedupeKey IN (:keys)")
    suspend fun markVal(keys: List<String>)

    @Query("DELETE FROM learning_rows WHERE dedupeKey = :key")
    suspend fun delete(key: String)

    @Query("DELETE FROM learning_rows WHERE id IN (SELECT id FROM learning_rows ORDER BY weight ASC, ts ASC LIMIT :n)")
    suspend fun deleteLowestWeight(n: Int)

    @Query("DELETE FROM learning_rows")
    suspend fun clearAll()
}

/**
 * Step 9: the training-run log. Newest first; the Brain screen never has to
 * guess what happened — every run has a row with a state and a sentence.
 */
@Dao
interface TrainingRunDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(run: host.vorv.data.entity.TrainingRunEntity): Long

    @Query("UPDATE training_runs SET state = :state, finishedAt = :finishedAt, generation = :generation, steps = :steps, trainLoss = :trainLoss, valLoss = :valLoss, seconds = :seconds, message = :message, decision = :decision, corpusRows = :corpusRows WHERE id = :id")
    suspend fun finish(
        id: Long,
        state: String,
        finishedAt: Long,
        generation: Int,
        steps: Int,
        trainLoss: Double?,
        valLoss: Double?,
        seconds: Double?,
        message: String,
        decision: String,
        corpusRows: Int,
    )

    @Query("SELECT * FROM training_runs ORDER BY startedAt DESC, id DESC LIMIT :limit")
    suspend fun recent(limit: Int = 20): List<host.vorv.data.entity.TrainingRunEntity>

    /** 0.9.48: the Brain screen follows a live run instead of waiting for a tap. */
    @Query("SELECT * FROM training_runs ORDER BY startedAt DESC, id DESC LIMIT :limit")
    fun observeRecent(limit: Int = 20): Flow<List<host.vorv.data.entity.TrainingRunEntity>>

    /** 0.9.48: worker progress written while the synchronous trainer is still running. */
    @Query("UPDATE training_runs SET message = :message, seconds = :seconds WHERE id = :id AND state = 'running'")
    fun updateProgress(id: Long, message: String, seconds: Double?)

    @Query("SELECT COUNT(*) FROM training_runs WHERE state = 'running'")
    suspend fun runningCount(): Int

    // A-40: the age predicate is the point. Without it this UPDATE also
    // marked the row the worker had just inserted at :now, so every run
    // recorded itself as "killed before it finished" the moment it started.
    @Query(
        "UPDATE training_runs SET state = 'failed', finishedAt = :now, message = :why " +
            "WHERE state = 'running' AND startedAt < :now",
    )
    suspend fun failStale(now: Long, why: String)

    @Query("DELETE FROM training_runs")
    suspend fun clearAll()
}
