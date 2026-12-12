package host.vorv.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import host.vorv.data.VorvPrefs
import host.vorv.kernel.TaskStateStore
import host.vorv.tools.Attempt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * After a phone restart, a task that was running is gone — Android does not
 * resume work for an app it killed. The one honest thing left is to tell him
 * that the work stopped, once, so the disappearance is not silent.
 *
 * This runs before any UI exists, from the system's boot broadcast, and posts
 * through [FinishNotifier] — the same channel, the same one-per-ending rule.
 */
class FinishBootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        val pending = goAsync()
        val appContext = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val prefs = VorvPrefs(appContext)
                if (!prefs.finishNotify.first()) return@launch
                // A process killed by the restart leaves its task in `current`;
                // a clean stop leaves it in `interrupted`. Either is a task that
                // did not reach its end.
                val store = TaskStateStore(appContext)
                val stopped = Attempt.of("reading the stopped task") {
                    store.readCurrent() ?: store.readInterrupted()
                } ?: return@launch
                FinishNotifier.post(
                    appContext,
                    FinishNotice(
                        taskId = stopped.taskId,
                        taskName = stopped.prompt,
                        outcome = FinishOutcome.FAILED,
                        line = "The phone restarted before this task finished. Open Vorv " +
                            "to pick up where it stopped.",
                    ),
                    enabled = true,
                    appVisible = false,
                )
            } finally {
                pending.finish()
            }
        }
    }
}
