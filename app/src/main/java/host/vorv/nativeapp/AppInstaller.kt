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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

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
            // failed install. Both are released on every exit path, and a silent
            // installer is reported instead of hanging the tool forever.
            //
            // A-62: the wait has two phases. The system's verdict gets the short
            // budget; STATUS_PENDING_USER_ACTION launches the approval dialog and
            // restarts the clock on the user's longer budget, so the first one
            // cannot expire while the owner is still deciding. While that dialog
            // is up the session is never abandoned: abandoning destroys the
            // staged data the owner is being asked to approve.
            val waits = InstallWait()
            val events = Channel<InstallEvent>(Channel.UNLIMITED)
            val action = "$ACTION_PREFIX${System.nanoTime()}"
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(c: Context?, intent: Intent?) {
                    val status = intent?.getIntExtra(PackageInstaller.EXTRA_STATUS, -1) ?: -1
                    val message = intent?.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
                    when (installVerdict(status)) {
                        InstallVerdict.Success -> events.trySend(InstallEvent.Finished(true, ""))
                        InstallVerdict.Failure -> events.trySend(
                            InstallEvent.Finished(false, "installer said: $message (status $status)"),
                        )
                        InstallVerdict.PendingUserAction -> {
                            // A-62: the system is asking the user to approve the
                            // install. Launch its dialog and stay registered — the
                            // final SUCCESS/FAILURE arrives on this same receiver
                            // after the answer.
                            val ask = intent?.parcelableIntent(Intent.EXTRA_INTENT)
                            if (ask == null) {
                                events.trySend(
                                    InstallEvent.Finished(
                                        false,
                                        "the installer asked for user action but supplied no approval dialog",
                                    ),
                                )
                            } else {
                                ask.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                try {
                                    context.startActivity(ask)
                                    events.trySend(InstallEvent.NeedsUser)
                                } catch (e: Exception) {
                                    events.trySend(
                                        InstallEvent.Finished(
                                            false,
                                            "could not show the installer's approval dialog: ${e.message}",
                                        ),
                                    )
                                }
                            }
                        }
                    }
                }
            }
            val result = try {
                val filter = IntentFilter(action)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    @Suppress("UnspecifiedRegisterReceiverFlag")
                    context.registerReceiver(receiver, filter)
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
                    // A-63: the pending-verdict path marks the wait finished, so
                    // finally would skip the abandon. Nothing was committed, so
                    // release the staged session here, before the event.
                    host.vorv.tools.Attempt.of("abandon the uncommitted install session") { installer.abandonSession(sessionId) }
                    events.trySend(InstallEvent.Finished(false, "commit failed: ${e.message}"))
                }
                awaitInstallOutcome(waits) { events.receive() }
            } finally {
                runCatching { context.unregisterReceiver(receiver) }
                // Cancelled (the owner pressed STOP) or no verdict: release the
                // session, or the write we already made stays allocated — unless
                // the owner's dialog is up, where abandoning would destroy the
                // install being approved (A-62).
                if (waits.shouldAbandon()) runCatching { installer.abandonSession(sessionId) }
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
        // #162: the result intent used to name an action nobody listened for, so
        // uninstall() always reported "asked the system" and a declined removal
        // was recorded as a passed check. A per-request action with a registered
        // receiver now carries the system's real verdict, exactly as install does.
        val action = "$UNINSTALL_ACTION.${System.nanoTime()}"
        val events = Channel<InstallEvent>(Channel.UNLIMITED)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                val status = intent?.getIntExtra(PackageInstaller.EXTRA_STATUS, -1) ?: -1
                val message = intent?.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
                when (installVerdict(status)) {
                    InstallVerdict.Success -> events.trySend(InstallEvent.Finished(true, ""))
                    InstallVerdict.Failure -> events.trySend(
                        InstallEvent.Finished(false, "the uninstaller said: $message (status $status)"),
                    )
                    InstallVerdict.PendingUserAction -> {
                        val ask = intent?.parcelableIntent(Intent.EXTRA_INTENT)
                        if (ask == null) {
                            events.trySend(
                                InstallEvent.Finished(
                                    false,
                                    "the uninstaller asked for user action but supplied no dialog",
                                ),
                            )
                        } else {
                            ask.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            try {
                                context.startActivity(ask)
                                events.trySend(InstallEvent.NeedsUser)
                            } catch (e: Exception) {
                                events.trySend(
                                    InstallEvent.Finished(
                                        false,
                                        "could not show the uninstaller's dialog: ${e.message}",
                                    ),
                                )
                            }
                        }
                    }
                }
            }
        }
        val waits = InstallWait()
        val outcome = try {
            val filter = IntentFilter(action)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                context.registerReceiver(receiver, filter)
            }
            val done = PendingIntent.getBroadcast(
                context,
                pkg.hashCode(),
                Intent(action).setPackage(context.packageName),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            ).intentSender
            context.packageManager.packageInstaller.uninstall(pkg, done)
            awaitInstallOutcome(waits, ::uninstallWaitTimeoutDetail) { events.receive() }
        } catch (e: Exception) {
            false to "uninstall of $pkg failed: ${e.javaClass.simpleName}: ${e.message ?: "no message"}"
        } finally {
            try {
                context.unregisterReceiver(receiver)
            } catch (t: Throwable) {
                android.util.Log.w("Vorv/Installer", "could not unregister the uninstall result receiver: ${t.message}")
            }
        }
        if (outcome.first) {
            Result(true, pkg, "uninstalled $pkg")
        } else {
            Result(false, pkg, outcome.second.ifBlank { "the uninstaller rejected the request for $pkg" })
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
         * How long the system gets to answer a committed install before a person
         * has to be involved. PackageInstaller normally answers in under a
         * second; a verdict that has not arrived in a minute is not coming. (R-4)
         */
        const val INSTALL_VERDICT_TIMEOUT_MS = 60_000L

        /**
         * A-62: once Android hands the install to the owner, the wait belongs to
         * a person, not the system. Its own longer budget means the 60 s clock
         * cannot expire while the approval dialog is on screen.
         */
        const val INSTALL_USER_ACTION_TIMEOUT_MS = 5 * 60_000L
        const val ACTION_PREFIX = "host.vorv.INSTALL_RESULT."
        const val UNINSTALL_ACTION = "host.vorv.UNINSTALL_RESULT"
    }
}

/** What one committed install is waiting for. */
internal enum class InstallPhase { SystemVerdict, UserAction }

/**
 * A-62 (follow-up): the two waits of one install.
 *
 * The system's verdict normally arrives well inside
 * [AppInstaller.INSTALL_VERDICT_TIMEOUT_MS]. A `STATUS_PENDING_USER_ACTION`
 * moves the install to [InstallPhase.UserAction], whose clock is
 * [AppInstaller.INSTALL_USER_ACTION_TIMEOUT_MS]: the dialog is answered by a
 * person, and a budget meant for a silent system must not expire the whole
 * wait while that person is reading.
 *
 * [shouldAbandon] is the R-4 cleanup rule narrowed by A-62: abandoning
 * "destroy[s] all staged data and render[s] it invalid"
 * (PackageInstaller#abandonSession), so it must never run while the approval
 * dialog the owner is answering is on screen.
 */
internal class InstallWait {
    var phase: InstallPhase = InstallPhase.SystemVerdict
        private set

    /** True once Android's approval dialog was handed to the system UI. */
    var dialogShown = false
        private set

    /** True once a final success/failure arrived (or the commit itself failed). */
    var finished = false
        private set

    val budgetMs: Long
        get() = when (phase) {
            InstallPhase.SystemVerdict -> AppInstaller.INSTALL_VERDICT_TIMEOUT_MS
            InstallPhase.UserAction -> AppInstaller.INSTALL_USER_ACTION_TIMEOUT_MS
        }

    /** The system asked the owner; the dialog is up and the long budget starts. */
    fun userActionShown() {
        dialogShown = true
        phase = InstallPhase.UserAction
    }

    /** A final answer arrived; nothing is left to wait for. */
    fun finish() {
        finished = true
    }

    /** Whether leaving now must release the staged session. */
    fun shouldAbandon(): Boolean = !finished && !dialogShown
}

/** What the install receiver can report while one install is committed. */
internal sealed interface InstallEvent {
    /** Android wants the owner: the approval dialog is on screen. */
    data object NeedsUser : InstallEvent

    /** A final answer: success, failure, or a commit that never left. */
    data class Finished(val ok: Boolean, val detail: String) : InstallEvent
}

/**
 * A-62 (follow-up): wait for one install's verdict, one event at a time.
 *
 * The wait restarts on [InstallWait.budgetMs] after `NeedsUser`, so the
 * system's clock cannot run out while the owner's dialog is up. The event
 * source is a parameter so a coroutine test drives this exact loop.
 */
internal suspend fun awaitInstallOutcome(
    waits: InstallWait,
    timeoutDetail: (InstallPhase) -> String = ::installWaitTimeoutDetail,
    receive: suspend () -> InstallEvent,
): Pair<Boolean, String> {
    while (true) {
        val event = withTimeoutOrNull(waits.budgetMs) { receive() }
            ?: return false to timeoutDetail(waits.phase)
        when (event) {
            InstallEvent.NeedsUser -> waits.userActionShown()
            is InstallEvent.Finished -> {
                waits.finish()
                return event.ok to event.detail
            }
        }
    }
}

/**
 * The honest sentence for a wait that ran out. A system phase with no answer
 * has no install in flight; a user phase with no answer still has the dialog
 * on screen, so it must not claim the install was abandoned.
 */
internal fun installWaitTimeoutDetail(phase: InstallPhase): String = when (phase) {
    InstallPhase.SystemVerdict ->
        "the installer did not answer within ${AppInstaller.INSTALL_VERDICT_TIMEOUT_MS / 1000}s, " +
            "so the install was abandoned — try again"
    InstallPhase.UserAction ->
        "Android's install dialog is still open after " +
            "${AppInstaller.INSTALL_USER_ACTION_TIMEOUT_MS / 1000}s and no verdict arrived. " +
            "The install was not abandoned: approving or cancelling the dialog still finishes it, " +
            "but Vorv will not see the result."
}

/**
 * The same wait, told in uninstall's words: there is no session to abandon, and
 * the removal may already have happened even though no verdict arrived.
 */
internal fun uninstallWaitTimeoutDetail(phase: InstallPhase): String = when (phase) {
    InstallPhase.SystemVerdict ->
        "the uninstaller did not answer within ${AppInstaller.INSTALL_VERDICT_TIMEOUT_MS / 1000}s; " +
            "the removal may or may not have happened — check the device"
    InstallPhase.UserAction ->
        "Android's uninstall dialog is still open after " +
            "${AppInstaller.INSTALL_USER_ACTION_TIMEOUT_MS / 1000}s and no verdict arrived. " +
            "Approving or cancelling it still finishes the removal, but Vorv will not see the result."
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

