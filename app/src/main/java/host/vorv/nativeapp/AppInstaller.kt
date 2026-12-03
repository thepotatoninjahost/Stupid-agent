package host.vorv.nativeapp

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.coroutines.resume

/**
 * Installs an APK the agent built, through the ordinary Android installer.
 *
 * No root, no system app, no `pm install` from a shell: a normal
 * `PackageInstaller` session, which means Android shows the same consent it
 * shows for any sideloaded app. That is the honest boundary — an app that
 * installed APKs silently would be malware-shaped.
 */
class AppInstaller(private val context: Context) {

    data class Result(val ok: Boolean, val packageName: String?, val detail: String)

    init {
        require(Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            "PackageInstaller sessions require Android 8+"
        }
    }

    /** Reads the package name from the APK itself — never guessed from a filename. */
    fun packageNameOf(apk: File): String? =
        context.packageManager.getPackageArchiveInfo(apk.absolutePath, 0)?.packageName

    fun installedVersion(pkg: String): Long? = try {
        context.packageManager.getPackageInfo(pkg, 0).longVersionCode
    } catch (e: PackageManager.NameNotFoundException) {
        null
    }

    suspend fun install(
        apk: File,
        replaceExisting: Boolean = true,
        /** Only a verified self-update may replace this app; see [installsOverSelf]. */
        allowSelfReplace: Boolean = false,
    ): Result =
        withContext(Dispatchers.IO) {
            if (!apk.isFile || apk.length() == 0L) {
                return@withContext Result(false, null, "APK not found or empty: ${apk.absolutePath}")
            }
            val pkg = packageNameOf(apk)
                ?: return@withContext Result(false, null,
                    "not a valid APK — Android could not read a package name from ${apk.name}")

            // #163: a project whose manifest declares this app's package would
            // replace Vorv while it is running — the one install that must never
            // happen, whoever asked for it.
            if (installsOverSelf(pkg, context.packageName, allowSelfReplace)) {
                return@withContext Result(false, pkg,
                    "refusing to install $pkg over this app: it declares Vorv's own package name, " +
                        "so installing it would replace the app that is running")
            }

            val existing = installedVersion(pkg)
            if (existing != null && !replaceExisting) {
                return@withContext Result(false, pkg, "$pkg is already installed (version $existing)")
            }

            val installer = context.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                .apply {
                    setAppPackageName(pkg) // required when replacing
                }
            val sessionId = try {
                installer.createSession(params)
            } catch (e: Exception) {
                return@withContext Result(false, pkg, "cannot open an install session: ${e.message}")
            }

            try {
                installer.openSession(sessionId).use { session ->
                    apk.inputStream().use { input ->
                        session.openWrite("base.apk", 0, apk.length()).use { out ->
                            input.copyTo(out)
                            session.fsync(out)
                        }
                    }
                }
            } catch (e: Exception) {
                installer.abandonSession(sessionId)
                return@withContext Result(false, pkg, "could not write the APK: ${e.message}")
            }

            // Commit, then wait for the real verdict from the system.
            //
            // R-4 (review 2026-11-14): this wait had no timeout and released
            // nothing when the caller was cancelled. A verdict that never arrived
            // — or a task the owner stopped — left an ACTION_PREFIX receiver
            // registered and a PackageInstaller session open, one of each per
            // failed install. Both are now released on every exit path, and a
            // silent installer is abandoned with an honest message instead of
            // hanging the tool forever.
            var receiver: BroadcastReceiver? = null
            var verdictArrived = false
            val result = try {
                withTimeoutOrNull(INSTALL_VERDICT_TIMEOUT_MS) {
                    suspendCancellableCoroutine<Pair<Boolean, String>> { cont ->
                        val action = "$ACTION_PREFIX${System.nanoTime()}"
                        val r = object : BroadcastReceiver() {
                            override fun onReceive(c: Context?, intent: Intent?) {
                                val status = intent?.getIntExtra(PackageInstaller.EXTRA_STATUS, -1) ?: -1
                                val message = intent?.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
                                fun finish(ok: Boolean, detail: String) {
                                    runCatching { context.unregisterReceiver(this) }
                                    verdictArrived = true
                                    if (cont.isActive) cont.resume(ok to detail)
                                }
                                when (installVerdict(status)) {
                                    InstallVerdict.Success -> finish(true, "")
                                    InstallVerdict.Failure ->
                                        finish(false, "installer said: $message (status $status)")
                                    InstallVerdict.PendingUserAction -> {
                                        // A-62: the system is asking the user to approve
                                        // the install. Launch its dialog and stay
                                        // registered — the final SUCCESS/FAILURE arrives
                                        // on this same receiver after the answer.
                                        val ask = intent?.parcelableIntent(Intent.EXTRA_INTENT)
                                        if (ask == null) {
                                            finish(false, "the installer asked for user action but supplied no approval dialog")
                                        } else {
                                            ask.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                            try {
                                                context.startActivity(ask)
                                            } catch (e: Exception) {
                                                finish(false, "could not show the installer's approval dialog: ${e.message}")
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        receiver = r
                        val filter = IntentFilter(action)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            context.registerReceiver(r, filter, Context.RECEIVER_NOT_EXPORTED)
                        } else {
                            @Suppress("UnspecifiedRegisterReceiverFlag")
                            context.registerReceiver(r, filter)
                        }
                        val pending = PendingIntent.getBroadcast(
                            context,
                            sessionId,
                            Intent(action).setPackage(context.packageName),
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
                        )
                        try {
                            context.packageManager.packageInstaller
                                .openSession(sessionId).use { session -> session.commit(pending.intentSender!!) }
                        } catch (e: Exception) {
                            runCatching { context.unregisterReceiver(r) }
                            verdictArrived = true
                            if (cont.isActive) cont.resume(false to "commit failed: ${e.message}")
                        }
                    }
                } ?: (false to "the installer did not answer within " +
                    "${INSTALL_VERDICT_TIMEOUT_MS / 1000}s, so the install was abandoned — try again")
            } finally {
                receiver?.let { runCatching { context.unregisterReceiver(it) } }
                // Cancelled (the owner pressed STOP) or no verdict: release the
                // session, or the write we already made stays allocated.
                if (!verdictArrived) runCatching { installer.abandonSession(sessionId) }
            }

            if (result.first) {
                Result(true, pkg, "installed $pkg (version ${installedVersion(pkg) ?: "?"})")
            } else {
                Result(false, pkg, result.second.ifBlank { "the installer rejected the APK" })
            }
        }

    /**
     * Uninstalls a package the agent installed. Never touches anything else.
     *
     * Returns a [Result] rather than a bare Boolean: the system call can fail
     * (no REQUEST_DELETE_PACKAGES on some OEM builds, package not found, policy
     * refusal) and a caller that only sees `false` has no way to say why, which
     * turns a real failure into "it did not work" for the model.
     */
    suspend fun uninstall(pkg: String): Result = withContext(Dispatchers.IO) {
        try {
            // The platform API wants a non-null result sender; this one is
            // fire-and-forget, so the intent goes nowhere and is not exported.
            val done = PendingIntent.getBroadcast(
                context,
                pkg.hashCode(),
                Intent(UNINSTALL_ACTION).setPackage(context.packageName),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            ).intentSender
            context.packageManager.packageInstaller.uninstall(pkg, done)
            // uninstall() only accepts the request; Android removes the package
            // asynchronously, so this says "asked", not "gone".
            Result(true, pkg, "asked the system to uninstall $pkg")
        } catch (e: Exception) {
            Result(false, pkg, "uninstall of $pkg failed: ${e.javaClass.simpleName}: ${e.message ?: "no message"}")
        }
    }

    companion object {
        /**
         * #163: an APK that declares this app's own package would be installed
         * over the running app. Pure so it can be pinned by a unit test.
         */
        internal fun installsOverSelf(
            target: String?,
            own: String?,
            allowSelfReplace: Boolean = false,
        ): Boolean = !allowSelfReplace && target != null && target == own

        /**
         * How long the system gets to answer a committed install. PackageInstaller
         * normally answers in under a second; a verdict that has not arrived in a
         * minute is not coming. (R-4)
         */
        const val INSTALL_VERDICT_TIMEOUT_MS = 60_000L
        const val ACTION_PREFIX = "host.vorv.INSTALL_RESULT."
        const val UNINSTALL_ACTION = "host.vorv.UNINSTALL_RESULT"
    }
}

/** What a PackageInstaller status means for the waiting install. */
internal enum class InstallVerdict { PendingUserAction, Success, Failure }

/**
 * A-62: STATUS_PENDING_USER_ACTION is not a failure — it carries the approval
 * dialog that must be launched before the final verdict.
 */
internal fun installVerdict(status: Int): InstallVerdict = when (status) {
    PackageInstaller.STATUS_PENDING_USER_ACTION -> InstallVerdict.PendingUserAction
    PackageInstaller.STATUS_SUCCESS -> InstallVerdict.Success
    else -> InstallVerdict.Failure
}

/** Typed on API 33+, untyped below it; the extras are the same either way. */
private fun Intent.parcelableIntent(key: String): Intent? =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        getParcelableExtra(key, Intent::class.java)
    } else {
        @Suppress("DEPRECATION")
        getParcelableExtra(key)
    }

