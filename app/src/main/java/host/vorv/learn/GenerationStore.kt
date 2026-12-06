package host.vorv.learn

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.security.MessageDigest

/**
 * Step 10: generations on disk, and the pointer that decides which one serves.
 *
 * Rules this class enforces rather than documents:
 *   * a generation is a file plus its hash; promotion is refused if the file is
 *     gone or its bytes changed, so "roll back" is always a pointer swap to a
 *     byte-identical artifact — never a re-download and never a rebuild;
 *   * the champion pointer only ever moves to a generation the gate accepted;
 *   * rollback moves back one accepted generation and says which one, or says
 *     there is nothing to go back to;
 *   * every write is followed by a read of what was written, because a file
 *     that claims to be saved and is not is worse than an error;
 *   * the index is replaced by one rename, never rewritten in place, and the
 *     previous readable copy is kept beside it. A damaged index is never
 *     treated as empty: writes refuse it rather than erase what it still holds.
 */
class GenerationStore(private val root: File) {

    private val indexFile = File(root, "generations.json")
    private val backupFile = File(root, "generations.json.bak")

    /**
     * #146: one lock per index file, shared by every store pointed at the same
     * root. The trainer and a GPU import each create their own
     * [GenerationStore], so an instance field would let them read the same
     * index and have the later write drop the other's record.
     */
    private val lock: Any = lockFor(root)

    data class Generation(
        val id: Int,
        val createdAt: Long,
        val origin: String,          // "phone" | "gpu"
        val artifactPath: String,
        val artifactSha256: String,
        val sizeBytes: Long,
        val valLoss: Double?,
        val accepted: Boolean,
        val decision: String,
        val corpusSha256: String,
        val config: String,
    )

    private data class Index(val generations: List<Generation>, val championId: Int?)

    sealed class Result {
        data class Ok(val message: String, val generation: Generation?) : Result()
        data class Refused(val message: String) : Result()
    }

    fun generations(): List<Generation> = read().generations

    fun champion(): Generation? {
        val index = read()
        return index.generations.firstOrNull { it.id == index.championId }
    }

    /**
     * The champion, only when it is a GPU generation whose file still verifies.
     * The engine asks this before loading: a champion whose bytes changed is not
     * served, it is reported.
     */
    fun servingGpuModel(): Generation? {
        val current = champion() ?: return null
        if (current.origin != ORIGIN_GPU) return null
        if (verify(current) != null) return null
        return current
    }

    /**
     * Adds a candidate. [accepted] comes from [PromotionGate] — this class does
     * not decide quality, it records the verdict and moves the pointer only
     * when the verdict was a win.
     */
    fun add(generation: Generation, accept: Boolean): Result = synchronized(lock) {
        val artifact = File(root, generation.artifactPath)
        if (!artifact.isFile) {
            return Result.Refused("The model file for generation ${generation.id} is missing, so it was not recorded.")
        }
        val actual = sha256(artifact)
        if (actual != generation.artifactSha256) {
            return Result.Refused(
                "The model file for generation ${generation.id} does not match its hash, so it was not recorded."
            )
        }
        val index = readStrict() ?: return Result.Refused(
            "The generation index at ${indexFile.path} could not be read, so generation ${generation.id} was not " +
                "recorded. Writing now would erase the generations already on disk; the index is left untouched " +
                "for repair.",
        )
        if (index.generations.any { it.id == generation.id }) {
            return Result.Refused("Generation ${generation.id} is already recorded.")
        }
        val record = generation.copy(
            sizeBytes = artifact.length(),
            accepted = accept,
            artifactSha256 = actual,
        )
        val next = Index(index.generations + record, if (accept) record.id else index.championId)
        write(next)?.let { return Result.Refused(it) }
        if (!accept) {
            return Result.Ok("Generation ${record.id} kept, not promoted: ${record.decision}", record)
        }
        return Result.Ok("Generation ${record.id} is now the champion.", record)
    }

    /** Moves the pointer to [id] if that generation exists, is accepted, and its file still verifies. */
    fun promote(id: Int): Result = synchronized(lock) {
        val index = readStrict() ?: return Result.Refused(
            "The generation index could not be read, so nothing was promoted and nothing was written.",
        )
        val target = index.generations.firstOrNull { it.id == id }
            ?: return Result.Refused("There is no generation $id.")
        if (!target.accepted) {
            return Result.Refused("Generation $id was refused by the gate when it was made, so it cannot serve.")
        }
        val verify = verify(target)
        if (verify != null) return Result.Refused(verify)
        write(Index(index.generations, id))?.let { return Result.Refused(it) }
        return Result.Ok("Now serving generation $id.", target)
    }

    /**
     * One tap back: the newest accepted generation older than the champion
     * whose file still verifies. #147: one damaged file used to block rollback
     * entirely, even when an older generation was still intact.
     */
    fun rollback(): Result = synchronized(lock) {
        val index = readStrict() ?: return Result.Refused(
            "The generation index could not be read, so nothing was rolled back and nothing was written.",
        )
        val current = index.championId ?: return Result.Refused("No generation is serving yet, so there is nothing to roll back.")
        val older = index.generations
            .filter { it.accepted && it.id < current }
            .sortedByDescending { it.id }
        if (older.isEmpty()) {
            return Result.Refused("Generation $current is the oldest one kept, so there is nothing to go back to.")
        }
        val failures = ArrayList<String>()
        for (candidate in older) {
            val failure = verify(candidate)
            if (failure == null) {
                write(Index(index.generations, candidate.id))?.let { return Result.Refused(it) }
                return Result.Ok("Went back to generation ${candidate.id}. Generation $current is still kept.", candidate)
            }
            failures += failure
        }
        return Result.Refused(
            "No older generation still verifies, so nothing was rolled back: ${failures.joinToString(" ")}",
        )
    }

    /** Why rollback to [g] would fail, or null when it is safe. */
    private fun verify(g: Generation): String? {
        val file = File(root, g.artifactPath)
        if (!file.isFile) return "Generation ${g.id}: its file is missing, so it cannot serve."
        if (sha256(file) != g.artifactSha256) {
            return "Generation ${g.id}: its file changed since it was recorded, so it cannot serve."
        }
        return null
    }

    private fun read(): Index = readStrict() ?: Index(emptyList(), null)

    /**
     * The index as stored, the backup when the primary will not parse, or null
     * when the file exists and neither copy can be read.
     *
     * Null is not "no generations". It means a write built from it would erase
     * the records still in the file, so every write path refuses instead.
     */
    private fun readStrict(): Index? {
        if (!indexFile.exists()) return Index(emptyList(), null)
        parse(indexFile)?.let { return it }
        if (backupFile.isFile) parse(backupFile)?.let { return it }
        return null
    }

    private fun parse(file: File): Index? = try {
        parseText(file.readText())
    } catch (t: Throwable) {
        null
    }

    private fun parseText(text: String): Index? = try {
        val parsed = JsonParser.parseString(text)
        if (!parsed.isJsonObject) null else {
            val obj = parsed.asJsonObject
            val list = obj.getAsJsonArray("generations") ?: JsonArray()
            val generations = list.mapNotNull { element ->
                if (!element.isJsonObject) return@mapNotNull null
                val o = element.asJsonObject
                Generation(
                    id = o.int("id") ?: return@mapNotNull null,
                    createdAt = o.long("createdAt") ?: 0L,
                    origin = o.string("origin") ?: "unknown",
                    artifactPath = o.string("artifactPath") ?: return@mapNotNull null,
                    artifactSha256 = o.string("artifactSha256") ?: "",
                    sizeBytes = o.long("sizeBytes") ?: 0L,
                    valLoss = o.double("valLoss"),
                    accepted = o.get("accepted")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false,
                    decision = o.string("decision") ?: "",
                    corpusSha256 = o.string("corpusSha256") ?: "",
                    config = o.string("config") ?: "",
                )
            }
            Index(generations, obj.int("championId"))
        }
    } catch (t: Throwable) {
        // A broken index must not be silently replaced with an empty one:
        // the caller sees no champion, and the file stays on disk for repair.
        null
    }

    /**
     * #148: null when the new index is on disk, otherwise the honest reason it
     * is not. Creating the directory, keeping the backup and reading the text
     * back can all fail; that failure used to escape as an exception out of
     * add/promote/rollback instead of a Refused message.
     */
    private fun write(index: Index): String? = try {
        if (!root.isDirectory && !root.mkdirs()) {
            "The generation index could not be written: ${root.path} could not be created. The previous index is untouched."
        } else {
            val text = render(index)
            // Keep the last readable index beside the live one before replacing it.
            // The replacement itself is one atomic rename, so a phone that dies
            // mid-write leaves the old index intact rather than a truncated file.
            if (indexFile.isFile) {
                val previous = indexFile.readText()
                if (parseText(previous) != null) writeAtomically(backupFile, previous)
            }
            writeAtomically(indexFile, text)
            if (indexFile.readText() == text) null
            else "The generation index did not survive being written, so the change was not recorded. The previous index is untouched."
        }
    } catch (e: java.io.IOException) {
        writeFailure(e)
    } catch (e: IllegalStateException) {
        writeFailure(e)
    } catch (e: SecurityException) {
        writeFailure(e)
    }

    private fun writeFailure(e: Exception): String =
        "The generation index could not be written (${e.message ?: e.javaClass.simpleName}), so the change was " +
            "not recorded. The previous index is untouched."

    private fun render(index: Index): String {
        val list = JsonArray()
        for (g in index.generations) {
            list.add(JsonObject().apply {
                addProperty("id", g.id)
                addProperty("createdAt", g.createdAt)
                addProperty("origin", g.origin)
                addProperty("artifactPath", g.artifactPath)
                addProperty("artifactSha256", g.artifactSha256)
                addProperty("sizeBytes", g.sizeBytes)
                if (g.valLoss == null) add("valLoss", null) else addProperty("valLoss", g.valLoss)
                addProperty("accepted", g.accepted)
                addProperty("decision", g.decision)
                addProperty("corpusSha256", g.corpusSha256)
                addProperty("config", g.config)
            })
        }
        val obj = JsonObject().apply {
            add("generations", list)
            if (index.championId == null) add("championId", null) else addProperty("championId", index.championId)
        }
        return obj.toString()
    }

    private fun JsonObject.string(key: String): String? =
        get(key)?.takeIf { it.isJsonPrimitive }?.asString

    private fun JsonObject.int(key: String): Int? =
        get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asInt

    private fun JsonObject.long(key: String): Long? =
        get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asLong

    private fun JsonObject.double(key: String): Double? =
        get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asDouble

    companion object {
        const val ORIGIN_PHONE = "phone"
        const val ORIGIN_GPU = "gpu"

        private val locks = java.util.concurrent.ConcurrentHashMap<String, Any>()

        private fun lockFor(root: File): Any {
            val key = try {
                root.canonicalPath
            } catch (e: java.io.IOException) {
                // One store still names one index; fall back to the absolute
                // path rather than letting a lock lookup fail the write.
                root.absolutePath
            }
            return locks.computeIfAbsent(key) { Any() }
        }

        fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    digest.update(buffer, 0, read)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
