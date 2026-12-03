package host.vorv.watchdog

import android.content.Context
import android.os.Build
import android.util.Log
import host.vorv.tools.Attempt
import java.io.File
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec

/**
 * PatchKeys — the device-local patch signing keypair (audit C-2).
 *
 * WHY THIS EXISTS: the audited HotPatcher accepted any .dex file that was
 * listed in a manifest whose hash the manifest itself carried — a
 * self-attested file loading into the app process with zero cryptographic
 * proof of origin. A patch must be SIGNED: the healer signs every dex it
 * compiles with this keypair, and HotPatcher refuses (not skips) any dex
 * whose signature does not verify against the device public key.
 *
 * KEY STORAGE:
 *  - Primary: Android Keystore ("vorv-patch-key"), hardware-backed where
 *    available. The `Ed25519` KeyPairGenerator name is registered by
 *    AndroidKeyStore only from Android 15 (API 35). API 31-34 get an EC
 *    P-256 key instead, because the provider there registers EC/RSA/XDH but
 *    no ED25519 — asking for Ed25519 below 35 throws, and the old code
 *    silently dropped every such install to a software key.
 *  - A-93: the algorithm of an EXISTING Keystore alias is read from the key
 *    itself, never chosen from the OS version, so a key created before an
 *    OS upgrade keeps signing and verifying with its own algorithm. A key
 *    in any other algorithm is refused rather than mis-signed.
 *  - Fallback (no Keystore provider — e.g. Robolectric in unit tests, or an
 *    unusual device): a software keypair persisted under noBackupFilesDir
 *    with 0700 permissions. Existing software material is reused even when
 *    the Keystore has since become available: it is the identity that may
 *    already have signed installed patches, and promoting the device to a
 *    fresh Keystore key would quarantine every one of them.
 *  - A software keypair that cannot be parsed can neither sign nor verify.
 *    It is removed and a fresh pair is generated rather than left in place
 *    to shadow a working backend forever.
 *
 * The private key never leaves the Keystore on the primary path. For this
 * single-user, never-published threat model the software fallback is still a
 * real boundary against every actor except the user themselves, and it keeps
 * the sign/verify path honest everywhere.
 *
 * SIGNATURE FORMAT: "ALG:base64(sig)" over the exact dex bytes (Ed25519:
 * PureEdDSA; ECDSA: SHA256withECDSA).
 */
object PatchKeys {

    private const val TAG = "Vorv/PatchKeys"
    private const val KS_ALIAS = "vorv-patch-key"
    private const val FALLBACK_DIR = "patchkeys"
    private const val FALLBACK_PRIV = "patch.key"
    private const val FALLBACK_PUB = "patch.pub"

    private const val ALG_ED25519 = "Ed25519"
    private const val ALG_EC = "EC"

    /** Conscrypt reports an Ed25519 key by OID as well as by name. */
    private const val ED25519_OID = "1.3.101.112"

    /** Algorithm actually in use on this device, e.g. "Ed25519". */
    @Volatile
    private var algorithm: String? = null

    /** Cached public key (verification is on the boot path — keep it hot). */
    @Volatile
    private var cachedPublic: PublicKey? = null

    @Volatile
    private var softwarePrivate: PrivateKey? = null

    /**
     * Ensure a keypair exists. Safe to call repeatedly; returns the signing
     * algorithm name, or null when no key material could be produced (in
     * which case signing AND verification both fail closed).
     */
    @Synchronized
    fun ensureKeys(context: Context): String? {
        algorithm?.let { return it }

        // An existing software pair is this device's patch identity. It may
        // have signed installed patches on Android 13/14 (where the Keystore
        // "Ed25519" generator name is not registered) or on API 31/32.
        // Creating a Keystore key now would change that identity, so usable
        // software material always wins over making a new key.
        loadExistingSoftwareKeys(context)?.let {
            algorithm = it
            return it
        }

        // --- Primary: Android Keystore (fresh installs) ---
        tryKeystore()?.let {
            algorithm = it
            return it
        }

        // --- Fallback: software keypair under noBackupFilesDir ---
        createSoftwareKeys(context)?.let {
            algorithm = it
            return it
        }

        Log.e(TAG, "No signing backend available — patch sign/verify fail closed")
        return null
    }

    /** The public key in X.509/SPKI form (for consent records and logs). */
    fun publicKeyBytes(context: Context): ByteArray? {
        ensureKeys(context)
        return cachedPublic?.encoded
    }

    /**
     * Sign [data] with the device patch key. Returns "ALG:base64(sig)" or
     * null when signing is unavailable (fail closed — caller must refuse
     * to register the patch).
     */
    fun sign(context: Context, data: ByteArray): String? {
        val alg = ensureKeys(context) ?: return null
        return runCatching {
            val sig = Signature.getInstance(jcaAlgorithm(alg))
            sig.initSign(privateKey(context, alg))
            sig.update(data)
            encodeSignature(alg, sig.sign())
        }.onFailure {
            Log.e(TAG, "sign failed: ${it.message}", it)
        }.getOrNull()
    }

    /**
     * Verify [data] against [encodedSignature] ("ALG:base64(sig)") using the
     * device public key. Any mismatch, unknown algorithm, or missing key
     * material returns false — callers REFUSE, never skip.
     */
    fun verify(context: Context, data: ByteArray, encodedSignature: String): Boolean {
        val alg = ensureKeys(context) ?: return false
        val pub = cachedPublic ?: return false
        val (sigAlg, sigBytes) = decodeSignature(encodedSignature) ?: return false
        if (sigAlg != alg) return false
        return runCatching {
            val verifier = Signature.getInstance(jcaAlgorithm(alg))
            verifier.initVerify(pub)
            verifier.update(data)
            verifier.verify(sigBytes)
        }.getOrDefault(false)
    }

    // ------------------------------------------------------------------
    // Android Keystore backend
    // ------------------------------------------------------------------
    /**
     * Algorithm for a new Keystore key, or for the alias already present.
     *
     * A new key uses the `Ed25519` generator only from Android 15 (API 35),
     * where AndroidKeyStore registers that name; API 31-34 get EC P-256,
     * which the provider registers on every supported level.
     *
     * An EXISTING key dictates its own algorithm (A-93). A phone that made an
     * EC key before upgrading to Android 13+ must keep signing EC: choosing
     * Ed25519 from the OS version builds an Ed25519 Signature around an EC
     * private key (initSign throws, so signing returns null) and rejects
     * every old "EC:" signature on the algorithm check. Conscrypt reports an
     * Ed25519 key by OID as well as by name, so both forms are accepted.
     */
    internal fun keystoreAlgorithmFor(existingKeyAlgorithm: String?, sdkInt: Int): String? = when {
        existingKeyAlgorithm == null -> if (sdkInt >= 35) ALG_ED25519 else ALG_EC
        isEd25519(existingKeyAlgorithm) -> ALG_ED25519
        existingKeyAlgorithm.equals(ALG_EC, ignoreCase = true) -> ALG_EC
        else -> null
    }

    /**
     * Digests a new Keystore signing key is authorized for. The
     * KeyGenParameterSpec documentation requires this for EC signing keys
     * ("Digests must be specified for: RSA and EC signing/verification
     * keys"); without it the certificate-signing path reports "Key not
     * authorized for any digests -- can't sign". Ed25519 is pure EdDSA and
     * CTS generates it with DIGEST_NONE.
     */
    internal fun keystoreDigestsFor(alg: String): List<String> =
        if (alg == ALG_EC) {
            listOf(android.security.keystore.KeyProperties.DIGEST_SHA256)
        } else {
            listOf(android.security.keystore.KeyProperties.DIGEST_NONE)
        }

    private fun isEd25519(alg: String): Boolean =
        alg.equals(ALG_ED25519, ignoreCase = true) ||
            alg == ED25519_OID ||
            alg.equals("EdDSA", ignoreCase = true)

    private fun tryKeystore(): String? = runCatching {
        val ks = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = ks.getCertificate(KS_ALIAS)?.publicKey
        val alg = keystoreAlgorithmFor(existing?.algorithm, Build.VERSION.SDK_INT)
        if (alg == null) {
            Log.w(
                TAG,
                "patch key alias holds an unsupported algorithm (${existing?.algorithm}) — not using it",
            )
            return null
        }
        if (existing != null) {
            cachedPublic = existing
            return alg
        }
        val kpg = KeyPairGenerator.getInstance(
            if (alg == ALG_ED25519) ALG_ED25519 else ALG_EC,
            "AndroidKeyStore",
        )
        val spec = android.security.keystore.KeyGenParameterSpec.Builder(
            KS_ALIAS,
            android.security.keystore.KeyProperties.PURPOSE_SIGN or
                android.security.keystore.KeyProperties.PURPOSE_VERIFY,
        ).apply {
            if (alg == ALG_EC) {
                setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            }
            setDigests(*keystoreDigestsFor(alg).toTypedArray())
        }.build()
        kpg.initialize(spec)
        val kp = kpg.generateKeyPair()
        // Keystore-backed private key is not exportable — record only the
        // public half; signing goes through the Keystore entry.
        cachedPublic = ks.getCertificate(KS_ALIAS)?.publicKey ?: kp.public
        alg
    }.onFailure {
        Log.w(TAG, "Keystore backend unavailable (${it.message}) — falling back to software keys")
    }.getOrNull()

    // ------------------------------------------------------------------
    // Software fallback backend
    // ------------------------------------------------------------------
    /** Algorithm used when a NEW software keypair must be created. */
    private val softwareAlgorithm: String
        get() = if (Build.VERSION.SDK_INT >= 33) ALG_ED25519 else ALG_EC

    /** The key-order used to parse an existing software pair: the key decides. */
    private val softwareParseOrder = listOf(ALG_ED25519, ALG_EC)

    private fun softwareDir(context: Context): File {
        // H-6: the fallback signing key must not be restorable onto another
        // device, so it lives in noBackupFilesDir, not filesDir.
        val dir = File(context.noBackupFilesDir, FALLBACK_DIR)
        dir.mkdirs()
        migrateLegacyFallback(context, dir)
        return dir
    }

    /**
     * Loads an existing software keypair, or returns null when there is none
     * (or it cannot be parsed — the caller then tries the Keystore and, if
     * needed, generates a fresh pair).
     */
    internal fun loadExistingSoftwareKeys(context: Context): String? {
        val dir = softwareDir(context)
        val privFile = File(dir, FALLBACK_PRIV)
        val pubFile = File(dir, FALLBACK_PUB)
        if (!privFile.exists() && !pubFile.exists()) return null
        if (!privFile.exists() || !pubFile.exists()) {
            // Half a keypair cannot sign; clear it so the next step can make
            // a complete one instead of tripping over the leftover forever.
            Log.e(TAG, "software patch key is incomplete — removing it")
            deleteQuietly(privFile)
            deleteQuietly(pubFile)
            return null
        }
        val parsed = Attempt.of("read the software patch key") {
            parseSoftwareKeyPair(privFile.readBytes(), pubFile.readBytes())
        }
        if (parsed == null) {
            // #128: a torn write (or a key in an algorithm this JVM cannot
            // read) can neither sign nor verify, so it cannot be the key that
            // signed an installed patch. Keeping it would make every later
            // call fail the same way; remove it and let the caller generate a
            // fresh pair (or use the Keystore) instead.
            Log.e(TAG, "software patch key does not parse — removing it so a fresh one can be made")
            deleteQuietly(privFile)
            deleteQuietly(pubFile)
            return null
        }
        softwarePrivate = parsed.second.private
        cachedPublic = parsed.second.public
        return parsed.first
    }

    private fun deleteQuietly(file: File) {
        if (!file.delete() && file.exists()) {
            Log.w(TAG, "could not delete unreadable patch key file ${file.name}")
        }
    }

    /** Creates and persists a fresh software keypair. */
    internal fun createSoftwareKeys(context: Context): String? =
        Attempt.of("create the software patch key") {
            val dir = softwareDir(context)
            val alg = softwareAlgorithm
            val kpg = KeyPairGenerator.getInstance(alg)
            if (alg == ALG_EC) kpg.initialize(ECGenParameterSpec("secp256r1"))
            val kp = kpg.generateKeyPair()
            File(dir, FALLBACK_PRIV).writeBytes(kp.private.encoded)
            File(dir, FALLBACK_PUB).writeBytes(kp.public.encoded)
            softwarePrivate = kp.private
            cachedPublic = kp.public
            alg
        }

    /**
     * Parses a software keypair with the algorithm of the KEY, not of the OS.
     * A key written on API 31/32 is EC and one written on API 33+ is
     * Ed25519; after an OS upgrade the other KeyFactory must still read it,
     * otherwise a good identity is discarded and its installed patches stop
     * verifying. Returns the algorithm name and the pair, or null.
     */
    internal fun parseSoftwareKeyPair(
        privBytes: ByteArray,
        pubBytes: ByteArray,
    ): Pair<String, KeyPair>? {
        for (alg in softwareParseOrder) {
            // A wrong algorithm is an expected probe result, not a swallowed
            // failure: the other name is tried next, and the caller decides
            // from the null return.
            val pair = try {
                val kf = KeyFactory.getInstance(alg)
                KeyPair(
                    kf.generatePublic(X509EncodedKeySpec(pubBytes)),
                    kf.generatePrivate(PKCS8EncodedKeySpec(privBytes)),
                )
            } catch (_: Exception) {
                null
            }
            if (pair != null) return alg to pair
        }
        return null
    }

    /**
     * H-6: moves a key the old build wrote to filesDir (and therefore into
     * cloud backup) into [dir]. Both paths are under /data/user/0/<pkg>/.
     *
     * The key is parsed before anything is deleted and the moved copy is
     * parsed again before the old files go, so a failure can only ever leave
     * the key where it was — never lose the key that signed installed patches.
     */
    internal fun migrateLegacyFallback(context: Context, dir: File) {
        try {
            val newPriv = File(dir, FALLBACK_PRIV)
            val newPub = File(dir, FALLBACK_PUB)
            if (newPriv.exists() && newPub.exists()) return
            val oldDir = File(context.filesDir, FALLBACK_DIR)
            val oldPriv = File(oldDir, FALLBACK_PRIV)
            val oldPub = File(oldDir, FALLBACK_PUB)
            if (!oldPriv.exists() || !oldPub.exists()) return

            val privBytes = oldPriv.readBytes()
            val pubBytes = oldPub.readBytes()
            if (parseSoftwareKeyPair(privBytes, pubBytes) == null) {
                Log.w(TAG, "legacy software patch key does not parse — left in place")
                return
            }

            newPriv.writeBytes(privBytes)
            newPub.writeBytes(pubBytes)
            if (parseSoftwareKeyPair(newPriv.readBytes(), newPub.readBytes()) == null) {
                Log.w(TAG, "moved software patch key does not parse — left the old one in place")
                return
            }

            oldPriv.delete()
            oldPub.delete()
            Log.i(TAG, "moved the software patch key out of backup")
        } catch (e: Exception) {
            Log.w(TAG, "could not move the software patch key out of backup: ${e.message}")
        }
    }

    private fun privateKey(context: Context, alg: String): PrivateKey? {
        if (softwarePrivate != null) return softwarePrivate
        // Keystore path: fetch the entry (the private key object is usable
        // for signing even though it cannot be exported).
        return runCatching {
            val ks = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val entry = ks.getEntry(KS_ALIAS, null) as? java.security.KeyStore.PrivateKeyEntry
            entry?.privateKey
        }.getOrNull()
    }

    // ------------------------------------------------------------------
    // Encoding helpers
    // ------------------------------------------------------------------
    private fun jcaAlgorithm(alg: String): String = when (alg) {
        ALG_ED25519 -> "Ed25519"
        ALG_EC -> "SHA256withECDSA"
        else -> alg
    }

    private fun encodeSignature(alg: String, sig: ByteArray): String =
        "$alg:" + android.util.Base64.encodeToString(
            sig, android.util.Base64.NO_WRAP)

    private fun decodeSignature(encoded: String): Pair<String, ByteArray>? {
        val idx = encoded.indexOf(':')
        if (idx <= 0) return null
        val alg = encoded.substring(0, idx)
        val bytes = runCatching {
            android.util.Base64.decode(encoded.substring(idx + 1), android.util.Base64.NO_WRAP)
        }.getOrNull() ?: return null
        return alg to bytes
    }

    /** Test seam: forget cached key state between tests sharing a sandbox. */
    @Synchronized
    fun resetForTest() {
        algorithm = null
        cachedPublic = null
        softwarePrivate = null
    }
}
