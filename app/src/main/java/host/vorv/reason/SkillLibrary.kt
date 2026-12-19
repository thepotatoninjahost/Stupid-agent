package host.vorv.reason

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import host.vorv.data.VorvDatabase
import host.vorv.data.entity.ProcedureEntity
import host.vorv.data.entity.ProcedureUseEntity
import host.vorv.tools.Tool
import java.security.MessageDigest
import java.util.UUID

data class ProcedureStep(
    val tool: String,
    val argsJson: String = "{}",
)

data class Procedure(
    val id: String = UUID.randomUUID().toString(),
    /** Normalized task label used to match a later similar task. */
    val name: String,
    val steps: List<ProcedureStep>,
    val preconditions: List<String> = emptyList(),
    val postcondition: String = "",
    val toolFingerprint: String,
    val status: String = STATUS_PROMOTED,
    val verifiedTaskId: String,
    val successCount: Int = 0,
    val failCount: Int = 0,
    val createdAt: Long,
    val updatedAt: Long,
) {
    companion object {
        const val STATUS_PROMOTED = "promoted"
        const val STATUS_DEMOTED = "demoted"
        const val STATUS_INVALIDATED = "invalidated"
    }
}

data class ProcedureUse(
    val id: String = UUID.randomUUID().toString(),
    val procedureId: String,
    val taskId: String,
    val ok: Boolean,
    val reason: String,
    val at: Long,
)

interface ProcedureStore {
    fun byName(name: String): Procedure?
    fun byId(id: String): Procedure?
    fun all(): List<Procedure>
    fun put(procedure: Procedure)
    fun recordUse(use: ProcedureUse)
    fun usesFor(procedureId: String): List<ProcedureUse>
}

/** Deterministic in-memory procedure store for unit tests and in-process use. */
class InMemoryProcedureStore : ProcedureStore {
    private val map = LinkedHashMap<String, Procedure>()
    private val uses = mutableListOf<ProcedureUse>()

    @Synchronized
    override fun byName(name: String): Procedure? = map.values.firstOrNull { it.name == name }

    @Synchronized
    override fun byId(id: String): Procedure? = map[id]

    @Synchronized
    override fun all(): List<Procedure> = map.values.toList()

    @Synchronized
    override fun put(procedure: Procedure) {
        map[procedure.id] = procedure
    }

    @Synchronized
    override fun recordUse(use: ProcedureUse) {
        uses += use
    }

    @Synchronized
    override fun usesFor(procedureId: String): List<ProcedureUse> =
        uses.filter { it.procedureId == procedureId }
}

/** Room-backed procedure storage (procedures + procedure_uses tables). */
class RoomProcedureStore(private val db: VorvDatabase) : ProcedureStore {
    private val gson = Gson()
    private val stepsType = object : TypeToken<List<ProcedureStep>>() {}.type
    private val stringsType = object : TypeToken<List<String>>() {}.type
    private val dao get() = db.reasonDao()

    override fun byName(name: String): Procedure? = dao.procedureByName(name)?.toProcedure()

    override fun byId(id: String): Procedure? = dao.procedureById(id)?.toProcedure()

    override fun all(): List<Procedure> = dao.allProcedures().map { it.toProcedure() }

    override fun put(procedure: Procedure) {
        dao.upsertProcedure(procedure.toEntity())
    }

    override fun recordUse(use: ProcedureUse) {
        dao.insertUse(
            ProcedureUseEntity(
                id = use.id,
                procedureId = use.procedureId,
                taskId = use.taskId,
                ok = use.ok,
                reason = use.reason,
                at = use.at,
            ),
        )
    }

    override fun usesFor(procedureId: String): List<ProcedureUse> =
        dao.usesFor(procedureId).map {
            ProcedureUse(
                id = it.id,
                procedureId = it.procedureId,
                taskId = it.taskId,
                ok = it.ok,
                reason = it.reason,
                at = it.at,
            )
        }

    private fun Procedure.toEntity(): ProcedureEntity {
        val existing = dao.procedureById(id)
        val storedId = existing?.id ?: id
        return ProcedureEntity(
            id = storedId,
            name = name,
            stepsJson = gson.toJson(steps, stepsType),
            preconditionsJson = gson.toJson(preconditions, stringsType),
            postcondition = postcondition,
            toolFingerprint = toolFingerprint,
            status = status,
            verifiedTaskId = verifiedTaskId,
            successCount = successCount,
            failCount = failCount,
            createdAt = createdAt,
            updatedAt = updatedAt,
        )
    }

    private fun ProcedureEntity.toProcedure(): Procedure = Procedure(
        id = id,
        name = name,
        steps = try {
            gson.fromJson(stepsJson, stepsType) ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        },
        preconditions = try {
            gson.fromJson(preconditionsJson, stringsType) ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        },
        postcondition = postcondition,
        toolFingerprint = toolFingerprint,
        status = status,
        verifiedTaskId = verifiedTaskId,
        successCount = successCount,
        failCount = failCount,
        createdAt = createdAt,
        updatedAt = updatedAt,
    )
}

/**
 * Procedure library (docs/PLAN-REASONING-CORE.md §8).
 *
 * A procedure is promoted only after a task ends ok and every recorded tool
 * result was a real success. Reuse checks the current tool schemas before it
 * runs; a changed schema invalidates the procedure, and a failed reuse step
 * demotes it. Every reuse or demotion records its task provenance.
 */
class SkillLibrary(
    private val store: ProcedureStore = InMemoryProcedureStore(),
    private val now: () -> Long = System::currentTimeMillis,
) {
    private data class RecordedStep(
        val tool: String,
        val argsJson: String,
        val ok: Boolean,
        val fingerprint: String,
    )

    private val candidates = HashMap<String, MutableList<RecordedStep>>()

    @Synchronized
    fun recordToolStep(
        taskId: String,
        tool: String,
        argsJson: String,
        ok: Boolean,
        fingerprint: String,
    ) {
        candidates.getOrPut(taskId) { mutableListOf() } +=
            RecordedStep(tool, argsJson, ok, fingerprint)
    }

    @Synchronized
    fun discardTask(taskId: String) {
        candidates.remove(taskId)
    }

    /**
     * Promote the recorded tool sequence for [taskId] only when the task ended
     * ok and every recorded tool result was successful. Returns the promoted
     * procedure, or null when the task is not eligible.
     */
    @Synchronized
    fun completeTask(
        taskId: String,
        taskLabel: String,
        taskOk: Boolean,
        postcondition: String = "task ended ok; every recorded tool step returned ok",
    ): Procedure? {
        val recorded = candidates.remove(taskId) ?: return null
        if (!taskOk || recorded.isEmpty() || recorded.any { !it.ok }) return null
        val name = normalizeLabel(taskLabel)
        if (name.isEmpty()) return null
        val at = now()
        val existing = store.byName(name)
        val procedure = Procedure(
            id = existing?.id ?: UUID.randomUUID().toString(),
            name = name,
            steps = recorded.map { ProcedureStep(it.tool, it.argsJson) },
            preconditions = listOf(name),
            postcondition = postcondition,
            toolFingerprint = recorded.joinToString("|") { "${it.tool}:${it.fingerprint}" },
            status = Procedure.STATUS_PROMOTED,
            verifiedTaskId = taskId,
            successCount = existing?.successCount ?: 0,
            failCount = existing?.failCount ?: 0,
            createdAt = existing?.createdAt ?: at,
            updatedAt = at,
        )
        store.put(procedure)
        return procedure
    }

    /**
     * Find a promoted procedure whose label matches and whose tool schemas
     * still match. A schema mismatch invalidates the stored procedure and
     * returns null with the reason recorded.
     */
    @Synchronized
    fun findReusable(
        taskLabel: String,
        tools: List<Tool>,
        taskId: String = "reuse-check",
    ): Procedure? {
        val name = normalizeLabel(taskLabel)
        val procedure = store.byName(name) ?: return null
        if (procedure.status != Procedure.STATUS_PROMOTED) return null
        val byName = tools.associateBy { it.name }
        val fingerprint = procedure.steps.mapNotNull { step ->
            byName[step.tool]?.let { tool -> "${step.tool}:${toolFingerprint(tool)}" }
        }.joinToString("|")
        val sameTools = procedure.steps.all { byName.containsKey(it.tool) }
        if (!sameTools || fingerprint != procedure.toolFingerprint) {
            val reason = if (!sameTools) {
                "a tool in the procedure is no longer in the roster"
            } else {
                "a tool schema changed"
            }
            val updated = procedure.copy(
                status = Procedure.STATUS_INVALIDATED,
                updatedAt = now(),
            )
            store.put(updated)
            store.recordUse(
                ProcedureUse(
                    procedureId = procedure.id,
                    taskId = taskId,
                    ok = false,
                    reason = "invalidated: $reason",
                    at = now(),
                ),
            )
            return null
        }
        return procedure
    }

    @Synchronized
    fun recordUse(
        procedure: Procedure,
        taskId: String,
        ok: Boolean,
        reason: String,
    ): Procedure {
        val at = now()
        store.recordUse(
            ProcedureUse(
                procedureId = procedure.id,
                taskId = taskId,
                ok = ok,
                reason = reason,
                at = at,
            ),
        )
        val updated = procedure.copy(
            status = if (ok) Procedure.STATUS_PROMOTED else Procedure.STATUS_DEMOTED,
            successCount = procedure.successCount + if (ok) 1 else 0,
            failCount = procedure.failCount + if (ok) 0 else 1,
            updatedAt = at,
        )
        store.put(updated)
        return updated
    }

    @Synchronized
    fun usesFor(procedureId: String): List<ProcedureUse> = store.usesFor(procedureId)

    @Synchronized
    fun all(): List<Procedure> = store.all()

    companion object {
        /** Extract the actual new user message from the kernel's prompt envelope. */
        fun taskLabel(prompt: String): String {
            val marker = "[New message]"
            val after = if (prompt.contains(marker)) {
                prompt.substringAfterLast(marker).trimStart()
            } else {
                prompt.trimStart()
            }
            // The prompt adds extra sections after a blank line (knowledge web,
            // reasoning evidence, project). They are context, not the task.
            return normalizeLabel(after.substringBefore("\n\n"))
        }

        fun normalizeLabel(raw: String): String =
            raw.trim().lowercase().replace(Regex("\\s+"), " ").take(300)

        fun fingerprint(schemaOrText: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(schemaOrText.toByteArray())
            return digest.joinToString("") { "%02x".format(it) }.take(16)
        }

        fun toolFingerprint(tool: Tool): String =
            fingerprint(tool.name + "\n" + tool.description + "\n" + tool.schema().toString())
    }
}
