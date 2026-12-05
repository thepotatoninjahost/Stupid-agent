package host.vorv.watchdog

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/**
 * HotPatcher — runtime code patching via DexClassLoader, HARDENED
 * (audit C-2).
 *
 * WHAT CHANGED vs the audited version:
 *
 *  1. SIGNATURE REQUIRED. Every patch dex must carry an Ed25519/ECDSA
 *     signature from the device patch keypair ([PatchKeys]) over its exact
 *     bytes, recorded in the manifest. The old code accepted a dex when a
 *     manifest entry was present and SKIPPED verification when it was
 *     missing — a self-attested file loading into the app process. Now a
 *     dex without a valid signature is REFUSED and quarantined, never
 *     skipped.
 *  2. USER CONSENT REQUIRED. A patch id must appear in the consent
 *     registry (written only after the user taps APPROVE in the consent
 *     dialog). Auto-generated patches go through the same consent bridge
 *     as app_intent and shell.
 *  3. VERSION GATES ENFORCED. minAppVersion/maxAppVersion from the
 *     manifest are checked against BuildConfig.VERSION_CODE.
 *  4. PATCHES ACTUALLY RUN. Verified loaders are registered in
 *     [PatchRegistry], and construction sites dispatch through the shared
 *     interfaces — the old code loaded classes no caller could ever use.
 *  5. PROBATION + AUTO-ROLLBACK (correctness gate). Every applied patch
 *     records its first-apply time. If the app crashes in a class a patch
 *     overrides within the probation window, [quarantineIfCrashed] deletes
 *     the patch at next launch — a fix that makes things worse undoes
 *     itself.
 *  6. NO REMOTE FETCHING (I-1, code review, 2026-11). Patch manifests are
 *     written ON DEVICE by the heal pipeline; nothing in the product ever
 *     downloads a manifest or a dex. A dead `fetchManifest()` (zero
 *     callers, zero tests — a network-egress surface for a feature that
 *     does not exist) was removed outright rather than shipped unused:
 *     smaller attack surface, same functionality. If remote patch
 *     distribution is ever built, it must arrive with its own review —
 *     HTTPS-pinned, allow-listed, signature-checked end to end.
 *
 * WHAT STAYS: the feature itself. Patches load, run, and repair the app —
 * now with proof of origin, user approval, and rollback.
 */
object HotPatcher {

    private const val TAG = "Vorv/HotPatcher"
    private const val PATCH_DIR = "hotpatch"
    private const val MANIFEST_FILE = "manifest.json"
    private const val LOAD_LOG_FILE = "load_log.json"
    private const val APPROVED_FILE = "approved.json"
    private const val QUARANTINE_DIR = "hotpatch_quarantine"

    /** Probation window: a crash in the patched class within this window rolls the patch back. */
    private const val PROBATION_MS = 72 * 60 * 60 * 1000L

    /** Serialises the JSON writes: the staging name is fixed, so two writers must not share it. */
    private val writeLock = Any()

    // ================================================================
    // Boot path
    // ================================================================

    /**
     * Load every patch that passes ALL gates. Must be called at the very
     * start of VorvApplication.onCreate (main process only — the watchdog
     * process never loads patches).
     *
     * Returns the ids of patches that were applied (registered in
     * PatchRegistry). Anything failing a gate is quarantined and reported
     * in the log — never silently skipped.
     */
    fun loadPendingPatches(context: Context): List<String> {
        val applied = mutableListOf<String>()
        runCatching {
            val patchDir = File(context.filesDir, PATCH_DIR)
            if (!patchDir.exists()) return emptyList()

            val manifest = readManifest(context)
            val approvedIds = readApprovedIds(context)

            patchDir.listFiles { f -> f.isFile && f.name.endsWith(".dex") }
                ?.forEach { dexFile ->
                    val patchId = dexFile.nameWithoutExtension
                    val entry = manifest?.patchEntry(patchId)

                    if (entry == null) {
                        quarantine(context, dexFile, "no manifest entry — refusing unsigned/unlisted dex")
                        return@forEach
                    }

                    // Gate 1: user consent. Two halves, both required: the id
                    // is in the registry, AND the manifest carries a token the
                    // device's security hardware signed for this exact patch
                    // after authenticating the user (PatchConsent). The second
                    // half is what makes "the user approved this" unfakeable —
                    // the registry alone is just a JSON file in the app's own
                    // storage, which any code in the app could have written.
                    if (patchId !in approvedIds) {
                        quarantine(context, dexFile, "not in the consent registry — the user never approved this patch")
                        return@forEach
                    }
                    val approvedClass = entry.optJSONArray("classes")?.optString(0).orEmpty()
                    val approveStatement = PatchConsent.statement(
                        patchId, approvedClass, entry.optString("sha256", ""))
                    if (!PatchConsent.verify(
                            context, approveStatement, entry.optString("approval", ""))) {
                        quarantine(context, dexFile,
                            "approval token missing or not signed by this device for this " +
                                "patch — refusing (the approval cannot be verified)")
                        return@forEach
                    }

                    // Gate 2: version window.
                    val minV = entry.optInt("minAppVersion", 0)
                    val maxV = entry.optInt("maxAppVersion", Int.MAX_VALUE)
                    val versionCode = host.vorv.BuildConfig.VERSION_CODE
                    if (versionCode < minV || versionCode > maxV) {
                        quarantine(context, dexFile, "version gate: app $versionCode not in [$minV, $maxV]")
                        return@forEach
                    }

                    // Gate 3+4: hash and cryptographic signature (C-2 core).
                    // #127: the dex is read ONCE and both gates check that same
                    // snapshot. It used to be read twice — once for the hash and
                    // again for the signature — which doubled the boot-path
                    // memory for a full-size patch, and let the two gates see
                    // different bytes if the file changed between the reads.
                    val dexBytes = dexFile.readBytes()
                    val expectedSha = entry.optString("sha256", "")
                    val actualSha = sha256Hex(dexBytes)
                    if (expectedSha.isBlank() || actualSha != expectedSha) {
                        quarantine(context, dexFile, "SHA-256 mismatch (expected=$expectedSha actual=$actualSha)")
                        return@forEach
                    }

                    val signature = entry.optString("signature", "")
                    if (signature.isBlank() ||
                        !PatchKeys.verify(context, dexBytes, signature)
                    ) {
                        quarantine(context, dexFile, "signature verification FAILED — refusing to load")
                        return@forEach
                    }

                    // Gate 5: dispatchable class present in the patch.
                    // N-L6 (VRA-2026-1103): a manifest entry without a classes
                    // list is quarantined like any other bad entry — the old
                    // code NPE'd on classes.length() and aborted the whole loop.
                    val classes = entry.optJSONArray("classes")
                    if (classes == null) {
                        quarantine(context, dexFile, "manifest entry has no classes list")
                        return@forEach
                    }
                    val classNames = (0 until classes.length()).map { classes.getString(it) }
                    if (classNames.none { PatchRegistry.isPatchableClass(it) }) {
                        quarantine(context, dexFile, "no dispatchable class in the patch")
                        return@forEach
                    }

                    // All gates passed — load and register. The loader must
                    // SHADOW the declared classes: a parent-first loader hands
                    // back the running app's class and the patch would never
                    // run (review C-1).
                    val odexDir = File(context.codeCacheDir, "hotpatch_odex").apply { mkdirs() }
                    val loader = PatchDexLoader(
                        dexFile.absolutePath,
                        odexDir.absolutePath,
                        context.classLoader,
                        classNames.toSet(),
                    )
                    // Gate 6: the patch class must really implement its dispatch
                    // interface AND be a different runtime class from the
                    // original before the loader is trusted.
                    var gateFailure: String? = null
                    val dispatchable = classNames.any { fqcn ->
                        val base = PatchRegistry.dispatchBaseFor(fqcn) ?: return@any false
                        val loaded = runCatching { loader.loadClass(fqcn) }.getOrNull()
                        if (loaded == null) {
                            gateFailure = "patch class $fqcn could not be loaded from the dex"
                            return@any false
                        }
                        if (!base.isAssignableFrom(loaded)) {
                            gateFailure = "patch class does not implement its dispatch interface"
                            return@any false
                        }
                        if (loaded.classLoader === base.classLoader) {
                            gateFailure =
                                "patch dex does not shadow the running class — refusing to register"
                            return@any false
                        }
                        true
                    }
                    if (!dispatchable) {
                        quarantine(
                            context,
                            dexFile,
                            gateFailure ?: "patch class does not implement its dispatch interface",
                        )
                        return@forEach
                    }

                    PatchRegistry.registerLoader(loader, classNames)
                    recordFirstApply(context, patchId)
                    recordLoadOutcome(context, patchId, "applied", classNames.joinToString(","))
                    applied.add(patchId)
                    Log.i(TAG, "Applied patch: $patchId (classes=$classNames)")
                }
        }.onFailure {
            Log.e(TAG, "Failed to load pending patches: ${it.message}", it)
        }
        return applied
    }

    // ================================================================
    // Registration (called by HealingAgent AFTER user approval)
    // ================================================================

    /**
     * Persist an approved patch: dex bytes into filesDir/hotpatch, a signed
     * manifest entry, and the consent record. Applies at next boot.
     *
     * [approval] must be the token the device's own security hardware signed
     * after it authenticated the user (see [PatchConsent]). Nothing else is
     * accepted: a patch without a genuine approval is refused here and
     * quarantined again at boot, so no code inside the app can register one
     * by claiming the user agreed.
     */
    fun registerApprovedPatch(
        context: Context,
        patchId: String,
        targetClass: String,
        dexBytes: ByteArray,
        sha256: String,
        signature: String,
        description: String,
        approval: String,
    ): Boolean {
        if (!PatchRegistry.isPatchableClass(targetClass)) {
            Log.e(TAG, "refusing to register patch for non-dispatchable class $targetClass")
            return false
        }
        if (!PatchKeys.verify(context, dexBytes, signature)) {
            Log.e(TAG, "refusing to register patch whose signature does not verify")
            return false
        }
        val statement = PatchConsent.statement(patchId, targetClass, sha256)
        if (!PatchConsent.verify(context, statement, approval)) {
            Log.e(TAG, "refusing to register $patchId: no device-signed approval for this " +
                "exact patch (the user did not authenticate, or the token does not match)")
            return false
        }
        return writeRegistration(
            context, patchId, targetClass, dexBytes, sha256, signature, description, approval)
    }

    /**
     * The write half of [registerApprovedPatch], separated so the manifest
     * and consent-registry write path stays testable on a machine with no
     * Keystore. It records [approval] in the manifest, and the boot path
     * re-verifies that token, so a bad one here cannot install anything.
     */
    internal fun writeRegistration(
        context: Context,
        patchId: String,
        targetClass: String,
        dexBytes: ByteArray,
        sha256: String,
        signature: String,
        description: String,
        approval: String,
    ): Boolean {
        return runCatching {
            val patchDir = File(context.filesDir, PATCH_DIR).apply { mkdirs() }

            // The consent registry is written FIRST: it is what makes the
            // patch loadable at the next boot, and reporting success while it
            // was missing described a registration the boot gate refuses.
            if (!recordConsent(context, patchId)) {
                Log.e(TAG,
                    "refusing to register $patchId: the consent registry could not be written")
                return@runCatching false
            }

            File(patchDir, "$patchId.dex").writeBytes(dexBytes)

            // Manifest entry (v2 format — signed).
            val manifestFile = File(patchDir, MANIFEST_FILE)
            val manifest = if (manifestFile.exists()) {
                JSONObject(manifestFile.readText())
            } else {
                JSONObject().put("version", 2).put("patches", JSONArray())
            }
            val patches = manifest.getJSONArray("patches")
            // Replace any stale entry with the same id.
            for (i in 0 until patches.length()) {
                if (patches.getJSONObject(i).optString("id") == patchId) {
                    patches.remove(i)
                    break
                }
            }
            patches.put(JSONObject().apply {
                put("id", patchId)
                put("sha256", sha256)
                put("signature", signature)
                put("approval", approval)
                put("classes", JSONArray().put(targetClass))
                put("minAppVersion", host.vorv.BuildConfig.VERSION_CODE)
                put("maxAppVersion", host.vorv.BuildConfig.VERSION_CODE + 10)
                put("description", description)
                put("createdAt", System.currentTimeMillis())
            })
            writeAtomically(manifestFile, manifest.toString())

            Log.i(TAG, "Patch $patchId registered (signed + approved; applies at next boot)")
            true
        }.onFailure {
            Log.e(TAG, "registerApprovedPatch failed: ${it.message}", it)
            false
        }.getOrDefault(false)
    }

    /**
     * Record the user's approval of [patchId] in the consent registry.
     * Writes a real JSONArray — verified by round-trip in tests.
     */
    fun markPendingApply(context: Context, patchId: String) {
        recordConsent(context, patchId)
    }

    /**
     * Writes the consent registry — a GENUINE JSONArray (the org.json
     * round-trip bug that silently deleted every approved patch is pinned by a
     * unit test). Returns false when the registry could not be written, so a
     * caller that promises a registration can tell the truth.
     */
    private fun recordConsent(context: Context, patchId: String): Boolean = runCatching {
        val patchDir = File(context.filesDir, PATCH_DIR).apply { mkdirs() }
        val ids = readApprovedIds(context).toMutableSet()
        ids.add(patchId)
        writeAtomically(
            File(patchDir, APPROVED_FILE),
            JSONObject().put("applied", JSONArray(ids)).toString(),
        )
        true
    }.onFailure {
        Log.e(TAG, "consent registry write failed for $patchId: ${it.message}", it)
    }.getOrDefault(false)

    /** The ids the user has approved (consent registry). */
    fun readApprovedIds(context: Context): Set<String> {
        return runCatching {
            val f = File(context.filesDir, "$PATCH_DIR/$APPROVED_FILE")
            if (!f.exists()) return emptySet()
            JSONObject(f.readText()).getJSONArray("applied")
                .let { arr -> (0 until arr.length()).map { arr.getString(it) }.toSet() }
        }.onFailure {
            Log.e(TAG, "consent registry unreadable: ${it.message}", it)
        }.getOrDefault(emptySet())
    }

    // ================================================================
    // Probation (correctness gate — auto-rollback)
    // ================================================================

    /**
     * If the app crashed in a class a patch overrides, and that patch is
     * still within its probation window, roll it back (quarantine + remove
     * from the consent registry) and return what was rolled back.
     * Called by VorvApplication at boot when a previous-boot crash is
     * detected.
     */
    fun quarantineIfCrashed(context: Context, crashedClass: String?): List<String> {
        if (crashedClass.isNullOrBlank()) return emptyList()
        val manifest = readManifest(context) ?: return emptyList()
        val rolledBack = mutableListOf<String>()
        val patchDir = File(context.filesDir, PATCH_DIR)
        val now = System.currentTimeMillis()

        for (i in 0 until manifest.patches().length()) {
            val entry = manifest.patches().getJSONObject(i)
            val classes = entry.optJSONArray("classes") ?: continue
            val overrides = (0 until classes.length()).any { classes.getString(it) == crashedClass }
            if (!overrides) continue

            val firstAppliedAt = entry.optLong("firstAppliedAt", 0L)
            // A zero stamp means the apply-time write failed, not that the
            // patch has outlived the probation window. Missing evidence of
            // age must not exempt a crashing patch from rollback, so a patch
            // with no stamp is treated as still in probation.
            val inProbation =
                firstAppliedAt == 0L || (now - firstAppliedAt) < PROBATION_MS
            if (!inProbation) continue

            val patchId = entry.optString("id")
            val dexFile = File(patchDir, "$patchId.dex")
            quarantine(context, dexFile,
                "probation rollback: app crashed in $crashedClass within 72h of applying")
            removeFromConsent(context, patchId)
            rolledBack.add(patchId)
        }
        if (rolledBack.isNotEmpty()) {
            Log.w(TAG, "Rolled back patches after crash in $crashedClass: $rolledBack")
        }
        return rolledBack
    }

    /** Record when a patch first took effect (probation start). */
    private fun recordFirstApply(context: Context, patchId: String) {
        runCatching {
            val manifest = readManifest(context) ?: return
            val entry = manifest.patchEntry(patchId) ?: return
            if (entry.optLong("firstAppliedAt", 0L) == 0L) {
                entry.put("firstAppliedAt", System.currentTimeMillis())
                writeAtomically(
                    File(context.filesDir, "$PATCH_DIR/$MANIFEST_FILE"), manifest.toString())
            }
        }
    }

    private fun removeFromConsent(context: Context, patchId: String) {
        runCatching {
            val ids = readApprovedIds(context).toMutableSet()
            ids.remove(patchId)
            val patchDir = File(context.filesDir, PATCH_DIR)
            val out = JSONObject().put("applied", JSONArray(ids))
            writeAtomically(File(patchDir, APPROVED_FILE), out.toString())
        }
    }

    // ================================================================
    // Internals
    // ================================================================

    private data class Manifest(val json: JSONObject) {
        fun patches(): JSONArray = json.optJSONArray("patches") ?: JSONArray()
        fun patchEntry(id: String): JSONObject? {
            val arr = patches()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                if (o.optString("id") == id) return o
            }
            return null
        }
    }

    /**
     * Replace [target] with [text] in one rename.
     *
     * The bytes are written to a staging file beside the target, flushed and
     * synced, and only then moved over the live file, so a reader sees either
     * the previous JSON or the new one — never the half-written middle. A
     * manifest cut off by a kill used to make [readManifest] return null and
     * every patch stop loading; the consent registry had the same failure.
     *
     * Oracle's `Files.move` javadoc, `ATOMIC_MOVE`: "The move is performed as
     * an atomic file system operation and all other options are ignored."
     * `FileDescriptor.sync`: "Force all system buffers to synchronize with the
     * underlying device."
     */
    private fun writeAtomically(target: File, text: String) = synchronized(writeLock) {
        val dir = target.parentFile ?: throw IOException("no directory for ${target.path}")
        dir.mkdirs()
        val staging = File(dir, "${target.name}.tmp")
        try {
            FileOutputStream(staging).use { out ->
                out.write(text.toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            try {
                Files.move(
                    staging.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (e: AtomicMoveNotSupportedException) {
                // A copy fallback would reintroduce the torn-write window this
                // exists to close, so refuse and leave the previous file live.
                throw IOException("cannot atomically replace ${target.path}", e)
            }
        } finally {
            // A failed write must not leave bytes a later reader could parse.
            if (staging.exists()) staging.delete()
        }
    }

    private fun readManifest(context: Context): Manifest? {
        return runCatching {
            val f = File(context.filesDir, "$PATCH_DIR/$MANIFEST_FILE")
            if (!f.exists()) null else Manifest(JSONObject(f.readText()))
        }.getOrNull()
    }

    /**
     * Move a refused/rolled-back dex out of the patch dir so it can never
     * be reconsidered, with the reason logged. Refuse ≠ skip.
     */
    private fun quarantine(context: Context, dexFile: File, reason: String) {
        Log.e(TAG, "PATCH REFUSED — ${dexFile.name}: $reason")
        val patchId = dexFile.nameWithoutExtension
        if (moveToQuarantine(context, dexFile)) {
            // A boot-time refusal used to exist only in logcat, so neither the
            // owner nor the agent could ever learn why a patch did not run.
            recordLoadOutcome(context, patchId, "refused", reason)
            return
        }
        // The move was refused. Leaving the dex in the patch directory means
        // the same refused file is reconsidered and re-logged on every boot,
        // so remove it; the reason stays in the load log.
        val removed = runCatching { dexFile.delete() }.getOrDefault(false)
        val fate = if (removed) "dex removed" else "dex could not be removed"
        Log.e(TAG, "quarantine failed for ${dexFile.name}: $fate")
        recordLoadOutcome(context, patchId, "refused", "$reason ($fate: quarantine unavailable)")
    }

    /**
     * Moves a refused dex out of the patch directory.
     *
     * `renameTo` reports failure as a false return rather than an exception,
     * and that result used to be ignored, so a refused move was invisible. If
     * the rename is refused we copy the bytes and delete the original; the
     * answer is whether the dex actually left the load path.
     */
    private fun moveToQuarantine(context: Context, dexFile: File): Boolean {
        val qDir = File(context.filesDir, QUARANTINE_DIR)
        if (!qDir.isDirectory && !qDir.mkdirs()) return false
        val target = File(qDir, "${System.currentTimeMillis()}_${dexFile.name}")
        if (dexFile.renameTo(target)) return true
        return runCatching {
            dexFile.copyTo(target, overwrite = true)
            dexFile.delete()
        }.getOrDefault(false)
    }

    /**
     * One line per patch, per boot: what happened and why. Kept in the patch
     * directory and read back by the crash_logs tool, so "did my patch load?"
     * is a question the app can answer about itself.
     */
    private fun recordLoadOutcome(context: Context, patchId: String, outcome: String, detail: String?) {
        try {
            val f = File(context.filesDir, "$PATCH_DIR/$LOAD_LOG_FILE")
            val arr = readLoadLog(f)
            arr.put(
                JSONObject()
                    .put("at", System.currentTimeMillis())
                    .put("patchId", patchId)
                    .put("outcome", outcome)
                    .put("detail", detail ?: "")
                    .put("version", host.vorv.BuildConfig.VERSION_CODE),
            )
            val keep = JSONArray()
            for (i in maxOf(0, arr.length() - 40) until arr.length()) keep.put(arr.getJSONObject(i))
            writeAtomically(f, keep.toString())
        } catch (e: Exception) {
            Log.e(TAG, "could not record patch outcome for $patchId: ${e.message}", e)
        }
    }

    /**
     * Reads the load log, starting a fresh one when the file on disk is not
     * JSON. A log cut off by a kill used to make `JSONArray(readText())` throw
     * on every later boot, so from that write on the app could never record
     * another outcome — the one file that explains refusals went silent for
     * good.
     */
    private fun readLoadLog(file: File): JSONArray {
        if (!file.isFile) return JSONArray()
        return runCatching { JSONArray(file.readText().ifBlank { "[]" }) }
            .getOrElse { JSONArray() }
    }

    /** The recorded outcomes, newest last; empty when no patch was ever seen. */
    fun loadLog(context: Context): List<String> {
        return try {
            val f = File(context.filesDir, "$PATCH_DIR/$LOAD_LOG_FILE")
            val arr = readLoadLog(f)
            val fmt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                val whenAt = fmt.format(java.util.Date(o.optLong("at")))
                val detail = o.optString("detail")
                "$whenAt  ${o.optString("patchId")}  ${o.optString("outcome")}" +
                    (if (detail.isBlank()) "" else "  ($detail)") +
                    "  [app ${o.optInt("version")}]"
            }
        } catch (e: Exception) {
            Log.e(TAG, "could not read the patch load log: ${e.message}", e)
            emptyList()
        }
    }

    /** SHA-256 as lowercase hex (shared with HealingAgent). */
    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256")
        return digest.digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
