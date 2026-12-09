package host.vorv.learn

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File

/**
 * Step 10a: intake of a bundle the GPU run produced.
 *
 * [GpuBundleZip] unwraps and hashes; [GpuImport] judges; this class does the
 * moving — one folder per GPU generation beside the phone's own generations,
 * then a record in [GenerationStore] whatever the verdict was, so a refusal is
 * readable later instead of disappearing.
 */
object GpuIntake {

    data class Outcome(
        val accepted: Boolean,
        val generation: Int,
        val artifact: File,
        val message: String,
    )

    sealed class Result {
        data class Done(val outcome: Outcome) : Result()
        data class Failed(val message: String) : Result()
    }

    /**
     * [zip] is a copy of the file the owner picked; [root] is the brain folder.
     * [champion] is the evaluation record of whatever is serving, or null when
     * nothing is serving yet.
     */
    fun import(
        zip: File,
        root: File,
        champion: PromotionGate.Report?,
        minModelBytes: Long = GpuImport.MIN_MODEL_BYTES,
    ): Result {
        val store = GenerationStore(root)
        val gpuRoot = File(root, "gpu")
        if (!gpuRoot.isDirectory && !gpuRoot.mkdirs()) {
            return Result.Failed("The brain folder could not be created at ${gpuRoot.path}, so nothing was imported.")
        }
        // #70: the bundle is unwrapped into a staging folder, not into its
        // final generation folder. A structural refusal therefore leaves no
        // empty gpu/generation-N behind: the directory is created only when
        // there is something to keep.
        val staging = File(gpuRoot, ".intake-${java.util.UUID.randomUUID()}")
        if (!staging.mkdirs()) {
            return Result.Failed("The import staging folder could not be created at ${staging.path}, so nothing was imported.")
        }
        val staged = File(staging, "model.gguf")

        val unwrapped = when (val read = GpuBundleZip.read(zip, staged)) {
            is GpuBundleZip.Result.Ok -> read
            is GpuBundleZip.Result.Failed -> {
                staging.deleteRecursively()
                return Result.Failed(read.message)
            }
        }
        // A-262: the bundle's ledger fingerprint is checked against the
        // exports actually on this phone before anything is moved or kept.
        val exportsSha256 = CorpusExport.fingerprints(
            File(root.parentFile ?: root, CorpusExport.FOLDER),
        )
        val verdict = GpuImport.check(unwrapped.bundle, champion, exportsSha256, minModelBytes)
        val accepted = verdict is GpuImport.Result.Accepted
        val manifest = (verdict as? GpuImport.Result.Accepted)?.manifest
        val decisionText = when (verdict) {
            is GpuImport.Result.Accepted -> PromotionGate.explain(verdict.decision)
            is GpuImport.Result.Refused -> verdict.message
        }
        if (verdict is GpuImport.Result.Refused && verdict.structural) {
            // Nothing about this file can ever serve, so it is not kept: the
            // owner asked for no half pieces, and 4 GB is a fifth of the budget.
            staging.deleteRecursively()
            return Result.Failed(decisionText)
        }
        val nextId = (store.generations().maxOfOrNull { it.id } ?: 0) + 1
        val target = File(gpuRoot, "generation-$nextId")
        if (!target.isDirectory && !target.mkdirs()) {
            staging.deleteRecursively()
            return Result.Failed("The brain folder could not be created at ${target.path}, so nothing was imported.")
        }
        val model = File(target, "model.gguf")
        val moved = staged.renameTo(model) || runCatching {
            staged.copyTo(model, overwrite = true)
            staged.delete()
            true
        }.getOrDefault(false)
        staging.deleteRecursively()
        if (!moved) {
            target.deleteRecursively()
            return Result.Failed("The model could not be moved into generation $nextId, so nothing was imported.")
        }
        val record = GenerationStore.Generation(
            id = nextId,
            createdAt = System.currentTimeMillis(),
            origin = GenerationStore.ORIGIN_GPU,
            artifactPath = model.relativeTo(root).path,
            artifactSha256 = unwrapped.bundle.modelSha256,
            sizeBytes = model.length(),
            valLoss = manifest?.valLoss ?: readLossFrom(unwrapped.bundle.manifestText),
            accepted = accepted,
            decision = decisionText,
            corpusSha256 = manifest?.corpusSha256 ?: readString(unwrapped.bundle.manifestText, "corpusSha256"),
            config = manifest?.config ?: readString(unwrapped.bundle.manifestText, "config"),
        )
        val added = store.add(record, accept = accepted)
        return when (added) {
            is GenerationStore.Result.Ok ->
                Result.Done(Outcome(accepted, nextId, model, added.message))

            is GenerationStore.Result.Refused -> {
                model.delete()
                target.deleteRecursively()
                Result.Failed(added.message)
            }
        }
    }

    private fun readLossFrom(manifestText: String): Double? =
        number(manifestText, "valLoss")

    private fun readString(manifestText: String, key: String): String = try {
        val parsed = JsonParser.parseString(manifestText)
        if (!parsed.isJsonObject) "" else {
            val obj: JsonObject = parsed.asJsonObject
            if (obj.has(key) && obj.get(key).isJsonPrimitive && obj.get(key).asJsonPrimitive.isString) {
                obj.get(key).asString
            } else {
                ""
            }
        }
    } catch (t: Throwable) {
        ""
    }

    private fun number(manifestText: String, key: String): Double? = try {
        val parsed = JsonParser.parseString(manifestText)
        if (!parsed.isJsonObject) null else {
            val obj = parsed.asJsonObject
            if (obj.has(key) && obj.get(key).isJsonPrimitive) obj.get(key).asDouble else null
        }
    } catch (t: Throwable) {
        null
    }
}
