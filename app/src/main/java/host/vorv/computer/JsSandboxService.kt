package host.vorv.computer

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process as AndroidProcess

/**
 * The JavaScript evaluator in its own `:js` process (review #16).
 *
 * The service's main thread only handles messages and stays responsive. The
 * script runs on a daemon worker; if it is stuck in a native call, the host
 * sends [JsSandboxProtocol.MSG_KILL] and this process exits, taking the stuck
 * thread with it. The host's next run starts a fresh process.
 */
class JsSandboxService : Service() {

    @Volatile
    private var worker: Thread? = null

    private val handler by lazy {
        Handler(Looper.getMainLooper()) { msg ->
            when (msg.what) {
                JsSandboxProtocol.MSG_RUN -> {
                    startRun(msg)
                    true
                }
                JsSandboxProtocol.MSG_KILL -> {
                    AndroidProcess.killProcess(AndroidProcess.myPid())
                    true
                }
                else -> false
            }
        }
    }

    private val messenger by lazy { Messenger(handler) }

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    private fun startRun(msg: Message) {
        val reply = msg.replyTo
        val data = msg.data
        val code = data.getString(JsSandboxProtocol.KEY_CODE)
        if (code == null) {
            replyResult(reply, false, "missing script code")
            return
        }
        val timeoutMs = data.getLong(JsSandboxProtocol.KEY_TIMEOUT, 1_000L).coerceAtLeast(1L)
        val maxOutput = data.getInt(JsSandboxProtocol.KEY_MAX_OUTPUT, 8_000)
        if (worker?.isAlive == true) {
            replyResult(reply, false, "the JS sandbox is busy with another script")
            return
        }
        val thread = Thread {
            val result = JsRuntime.run(
                code = code,
                timeoutMs = timeoutMs,
                maxOutput = maxOutput,
                onLine = { line ->
                    host.vorv.tools.Attempt.of("send JS line to caller") {
                        reply?.send(Message.obtain(null, JsSandboxProtocol.MSG_LINE).apply {
                            this.data = Bundle().apply {
                                putString(JsSandboxProtocol.KEY_LINE, line)
                            }
                        })
                    }
                },
            )
            replyResult(reply, result.timedOut, result.error)
        }.apply {
            isDaemon = true
            name = "vorv-js"
        }
        worker = thread
        thread.start()
    }

    private fun replyResult(reply: Messenger?, timedOut: Boolean, error: String?) {
        host.vorv.tools.Attempt.of("send JS result to caller") {
            reply?.send(Message.obtain(null, JsSandboxProtocol.MSG_RESULT).apply {
                data = Bundle().apply {
                    putBoolean(JsSandboxProtocol.KEY_TIMED_OUT, timedOut)
                    error?.let { putString(JsSandboxProtocol.KEY_ERROR, it) }
                }
            })
        }
    }
}
