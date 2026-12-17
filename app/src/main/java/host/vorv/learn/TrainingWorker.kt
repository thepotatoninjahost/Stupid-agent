package host.vorv.learn

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import host.vorv.MainActivity
import host.vorv.data.VorvDatabase

/**
 * Step 9: training on the phone, started by the owner's tap and allowed on
 * battery.
 *
 * There are deliberately no charging or thermal constraints: a tap is an
 * instruction to start now, and the run promotes itself to a foreground
 * service so the system does not cut it short for being in the background.
 * Every sentence the owner reads has to say that, not promise a charger the
 * request never asked for (code review finding 153).
 *
 * The worker is deliberately boring about success: every run writes a
 * `training_runs` row that starts as "running" and ends as promoted, refused,
 * stopped or failed with a sentence the owner can read. Nothing here can end
 * with a blank screen and no explanation.
 */
class TrainingWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val startedAt = System.currentTimeMillis()
        // 0.9.51: use the app's ONE Room instance. A second instance on the
        // same file writes to the same rows but Room invalidation is per
        // instance, so the Brain screen's observeRecent never fired and a live
        // run sat on "Training started." until a manual Refresh. The fallback
        // is for a process where VorvApplication is not the Application (tests
        // and a WorkManager-owned process).
        val appDb = try {
            (applicationContext as? host.vorv.VorvApplication)?.db
        } catch (t: Throwable) {
            null
        }
        val ownsDb = appDb == null
        val db = appDb ?: androidx.room.Room.databaseBuilder(
            applicationContext,
            VorvDatabase::class.java,
            "vorv.db",
        ).addMigrations(*VorvDatabase.ALL_MIGRATIONS).build()
        val runs = db.trainingRunDao()
        val ledger = LearningStore(db.learningDao())

        val stepsRequested = inputData.getInt(KEY_STEPS, DEFAULT_STEPS)
        var runId = -1L
        var rows = 0
        try {
            val ledgerRows = ledger.rows()
            rows = ledgerRows.size
            // A-40: failStale has no age predicate, so it must run BEFORE this
            // run inserts its own "running" row. After the insert it marked
            // the new row failed at the moment it started.
            runs.failStale(startedAt, "The process was killed before this run finished, so it is recorded as failed.")
            runId = runs.insert(
                host.vorv.data.entity.TrainingRunEntity(
                    startedAt = startedAt,
                    state = "running",
                    rung = "",
                    corpusRows = rows,
                    message = "Training started.",
                ),
            )
            activeRuns.add(runId)

            val settings = Trainer.Settings(
                budgetBytes = BrainPaths.budgetBytes(applicationContext),
                maxSteps = stepsRequested,
            )
            setForegroundQuietly("Preparing generation from $rows ledger rows")
            // 0.9.48: the run row is the owner's live status. The old worker
            // wrote only "Training started." and the final outcome, so the
            // Brain screen stayed RUNNING with no movement for the whole run.
            // Write measured progress to the row (throttled to avoid hammering
            // SQLite) and keep the notification in step.
            var lastRowWrite = 0L
            var lastNotify = 0L
            val outcome = Trainer(BrainPaths.dir(applicationContext)).run(
                rows = ledgerRows,
                settings = settings,
                // The system stops a worker when its constraints lapse or the
                // owner touches the phone; the loop must notice, not run on.
                shouldStop = { isStopped },
            ) { line ->
                val now = System.currentTimeMillis()
                if (now - lastRowWrite >= 300L) {
                    lastRowWrite = now
                    host.vorv.tools.Attempt.of("write training progress to the run row") {
                        runs.updateProgress(runId, line, (now - startedAt) / 1000.0)
                    }
                }
                if (now - lastNotify >= 1_000L) {
                    lastNotify = now
                    notify("Training the on-device brain", line)
                }
            }
            val state = when {
                outcome.paused -> "paused"
                !outcome.ran -> "stopped"
                outcome.promoted -> "promoted"
                else -> "refused"
            }
            runs.finish(
                id = runId,
                state = state,
                finishedAt = System.currentTimeMillis(),
                generation = outcome.generation,
                steps = outcome.steps,
                trainLoss = outcome.trainLoss.takeIf { it.isFinite() },
                valLoss = outcome.valLoss.takeIf { it.isFinite() },
                seconds = outcome.seconds.takeIf { it > 0 },
                message = outcome.message,
                decision = outcome.decision?.let { PromotionGate.explain(it) } ?: "",
                corpusRows = rows,
            )
            notify(notificationTitle(state), outcome.message)
            // A paused run is not a result: WorkManager may start it again.
            if (outcome.paused) {
                return Result.retry()
            }
            val data = workDataOf(
                KEY_STATE to state,
                KEY_GENERATION to outcome.generation,
                KEY_MESSAGE to outcome.message,
            )
            return Result.success(data)
        } catch (c: kotlinx.coroutines.CancellationException) {
            // Cancellation is the system reclaiming the process, not a failure.
            // The paused row is the promise made to the owner, so it must be
            // written even though this coroutine is already cancelled.
            recordPaused(runs, runId, rows)
            throw c
        } catch (t: Throwable) {
            val why = "Training failed: ${t.javaClass.simpleName}: ${t.message ?: "no message"}"
            try {
                runs.finish(runId, "failed", System.currentTimeMillis(), 0, 0, null, null, null, why, "", rows)
            } catch (inner: Throwable) {
                android.util.Log.e(TAG, "could not record the failed run: ${inner.message}", inner)
            }
            notify("Training failed", why)
            return Result.failure(Data.Builder().putString(KEY_MESSAGE, why).build())
        } finally {
            if (runId >= 0) activeRuns.remove(runId)
            if (ownsDb) {
                try {
                    db.close()
                } catch (t: Throwable) {
                    android.util.Log.w(TAG, "closing the database failed: ${t.message}")
                }
            }
        }
    }

    private suspend fun recordPaused(
        runs: host.vorv.data.dao.TrainingRunDao,
        runId: Long,
        rows: Int,
    ) {
        if (runId < 0) return
        val why = "Android stopped the run before it finished. Progress up to the last saved " +
            "checkpoint was kept; the next run continues from it."
        // This is reached from a cancelled coroutine. Room's suspend calls check
        // the caller's job on entry and throw instead of writing, so the row
        // would silently stay "running". NonCancellable is the documented way to
        // run suspending cleanup after cancellation (kotlinx.coroutines
        // NonCancellable: "allows the block to run even if the parent coroutine
        // is cancelled ... for performing cleanup operations if the cleanup
        // procedure is itself a suspend function").
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            try {
                runs.finish(runId, "paused", System.currentTimeMillis(), 0, 0, null, null, null, why, "", rows)
            } catch (t: Throwable) {
                android.util.Log.w(TAG, "could not record the paused run: ${t.message}")
            }
            notify("Training paused", why)
        }
    }

    /** The notification says what the row says; it never upgrades a stop into a promotion. */
    private fun notificationTitle(state: String): String = when (state) {
        "promoted" -> "A new generation is serving"
        "refused" -> "Training finished without a promotion"
        "stopped" -> "Training did not run"
        "paused" -> "Training paused"
        else -> "Training finished"
    }

    private var foregroundTried = false

    private suspend fun setForegroundQuietly(text: String) {
        if (foregroundTried) return
        foregroundTried = true
        try {
            setForeground(foregroundInfo(text))
        } catch (t: Throwable) {
            // WorkManager refuses foreground without the permission or type;
            // the run still proceeds and the row still records the outcome.
            android.util.Log.w(TAG, "training could not go foreground: ${t.message}")
        }
        // A missing notification permission is not a reason to stop learning;
        // the run row and the final notification-free log still say what happened.
    }

    private fun foregroundInfo(text: String): ForegroundInfo {
        // Android 14 rejects a foreground notification whose channel does not
        // exist yet (CannotPostForegroundServiceNotificationException), and the
        // failure kills the process. Ensure it here, before WorkManager promotes
        // the work, not later in notify().
        val nm = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureChannel(nm)
        return ForegroundInfo(CHANNEL_ID.hashCode(), buildNotification(text, ongoing = true), FOREGROUND_TYPE)
    }

    private fun notify(title: String, text: String) {
        if (!canNotify()) return
        val nm = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureChannel(nm)
        nm.notify(NOTIFICATION_ID, buildNotification("$title\n$text", ongoing = false))
    }

    /**
     * Ongoing while the work runs, dismissable once it has an answer: a result
     * the owner cannot swipe away is a result they cannot clear (code review
     * finding 152).
     */
    private fun buildNotification(text: String, ongoing: Boolean) =
        NotificationCompat.Builder(applicationContext, CHANNEL_ID)
        .setContentTitle("Vorv is training")
        .setContentText(text)
        .setStyle(NotificationCompat.BigTextStyle().bigText(text))
        .setSmallIcon(android.R.drawable.stat_sys_download)
        .setOngoing(ongoing)
        .setPriority(NotificationCompat.PRIORITY_LOW)
        .setContentIntent(
            PendingIntent.getActivity(
                applicationContext, 0, Intent(applicationContext, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            ),
        )
        .build()

    private fun ensureChannel(nm: NotificationManager) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Vorv training", NotificationManager.IMPORTANCE_LOW)
                    .apply { description = "Progress while the on-device brain trains" },
            )
        }
    }

    private fun canNotify(): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(applicationContext, android.Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    companion object {
        private const val TAG = "Vorv/Train"
        const val CHANNEL_ID = "vorv_training"
        private const val NOTIFICATION_ID = 4711
        private const val FOREGROUND_TYPE = 0x40000000 // FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        const val DEFAULT_STEPS = 240
        const val KEY_STEPS = "steps"
        const val KEY_STATE = "state"
        const val KEY_GENERATION = "generation"
        const val KEY_MESSAGE = "message"
        private const val WORK_NAME = "vorv-training"
        private const val KEY_OWNER_TAP = "owner_tap"
        private val activeRuns = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()

        /** True while this process is actually running [runId]. */
        fun isActive(runId: Long): Boolean = activeRuns.contains(runId)

        /**
         * Queues the run the owner just asked for. No constraints (WorkManager:
         * "By default, WorkRequests do not have any requirements and can run
         * immediately"): a tap is an explicit instruction to start now, however
         * full the battery, and the worker promotes itself to a foreground
         * service so the system does not cut it short for being in the
         * background. REPLACE because a newer tap supersedes an older one.
         */
        fun enqueue(context: Context, steps: Int = DEFAULT_STEPS) {
            val request = OneTimeWorkRequestBuilder<TrainingWorker>()
                .setInputData(workDataOf(KEY_STEPS to steps))
                .addTag(KEY_OWNER_TAP)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.REPLACE, request)
        }

        /**
         * Drops an old build's armed run (no owner-tap marker) without killing
         * a run the owner started and WorkManager restarted in a fresh process.
         * 0.9.48: every process start used to cancel the unique work, including
         * the process WorkManager started to continue the owner's own run.
         */
        fun cancelLegacyPending(context: Context) {
            try {
                val wm = WorkManager.getInstance(context)
                val infos = wm.getWorkInfosForUniqueWork(WORK_NAME).get()
                val legacy = infos.any { info ->
                    !info.tags.contains(KEY_OWNER_TAP) &&
                        (info.state == WorkInfo.State.ENQUEUED ||
                            info.state == WorkInfo.State.BLOCKED ||
                            info.state == WorkInfo.State.RUNNING)
                }
                if (legacy) wm.cancelUniqueWork(WORK_NAME)
            } catch (e: Exception) {
                android.util.Log.w(TAG, "could not check legacy training work: ${e.message}")
            }
        }

        /**
         * Drops all training work. Used by clear-all-data and kept for callers
         * that intentionally want every queued or paused run gone.
         */
        fun cancelPending(context: Context) {
            try {
                WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
            } catch (e: IllegalStateException) {
                // WorkManager is not initialised in some processes and in unit
                // tests; there is nothing queued there to drop.
                android.util.Log.w("TrainingWorker", "No WorkManager here: ${e.message}")
            }
        }
    }
}
